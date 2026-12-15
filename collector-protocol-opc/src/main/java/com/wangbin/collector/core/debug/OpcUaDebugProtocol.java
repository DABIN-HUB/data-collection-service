package com.wangbin.collector.core.debug;

import com.wangbin.collector.common.constant.ProtocolConstant;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.domain.entity.DeviceConnection;
import com.wangbin.collector.core.collector.protocol.opc.ua.address.OpcUaNodeIdResolver;
import org.eclipse.milo.opcua.sdk.client.DiscoveryClient;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.OpcUaClientConfigBuilder;
import org.eclipse.milo.opcua.sdk.client.identity.AnonymousProvider;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaExceptionStatus;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseDirection;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseDescription;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** 仅供明确批准的隔离匿名端点。正式适配器的发现流程可改选地址，故此处在建会话前固定完整端点。 */
@Component
public final class OpcUaDebugProtocol implements DebugProtocol {
    private final OpcUaNodeIdResolver resolver = new OpcUaNodeIdResolver();

    @Override
    public String protocol() {
        return ProtocolConstant.PROTOCOL_OPC_UA;
    }

    @Override
    public boolean supportsBrowse() {
        return true;
    }

    @Override
    public void configure(URI uri, Map<String, String> options, DeviceConnection config) {
        if (!"opc.tcp".equals(uri.getScheme()) || !Map.of("securityPolicy", "NONE", "securityMode", "NONE",
                "authType", "ANONYMOUS").equals(options)) throw new IllegalArgumentException();
        config.setUrl(uri.toASCIIString());
        config.setExtJson(new java.util.LinkedHashMap<>(options));
    }

    @Override
    public void validate(DataPoint point, DeviceConnection config) {
        if (!point.getAdditionalConfig().isEmpty() || !NodeId.parse(point.getAddress()).equals(resolver.resolve(point, config))) {
            throw new IllegalArgumentException();
        }
    }

    @Override
    public java.util.Optional<Reason> driverReason(Throwable cause) {
        return cause instanceof UaExceptionStatus failure ? classify(failure.getStatusCode()) : java.util.Optional.empty();
    }

    private static java.util.Optional<Reason> classify(StatusCode status) {
        if (status == null || !status.isBad()) return java.util.Optional.empty();
        // 低位含附加信息，比较主状态码；不能把普通坏质量一概判为地址错误。
        long code = status.value() & 0xffff0000L;
        if (code == StatusCodes.Bad_UserAccessDenied || code == StatusCodes.Bad_IdentityTokenInvalid
                || code == StatusCodes.Bad_IdentityTokenRejected || code == StatusCodes.Bad_UserSignatureInvalid
                || code == StatusCodes.Bad_NotReadable) return java.util.Optional.of(Reason.AUTH);
        if (code == StatusCodes.Bad_ServerTooBusy || code == StatusCodes.Bad_TcpServerTooBusy
                || code == StatusCodes.Bad_TooManySessions || code == StatusCodes.Bad_TooManyOperations) {
            return java.util.Optional.of(Reason.BUSY);
        }
        if (code == StatusCodes.Bad_NodeIdInvalid || code == StatusCodes.Bad_NodeIdUnknown) {
            return java.util.Optional.of(Reason.ADDRESS);
        }
        if (code == StatusCodes.Bad_SecurityChecksFailed || code == StatusCodes.Bad_SecurityModeRejected
                || code == StatusCodes.Bad_SecurityPolicyRejected || code == StatusCodes.Bad_SecurityModeInsufficient) {
            return java.util.Optional.of(Reason.SECURITY);
        }
        if (code == StatusCodes.Bad_Timeout || code == StatusCodes.Bad_RequestTimeout) return java.util.Optional.of(Reason.TIMEOUT);
        return java.util.Optional.empty();
    }

    @Override
    public Session session(Target target) {
        return new Session() {
            private OpcUaClient client;

            @Override
            public Stage connect() throws Exception {
                String url = target.connection().getUrl();
                var endpoints = target.await(DiscoveryClient.getEndpoints(url));
                var endpoint = endpoints.stream().filter(candidate -> url.equals(candidate.getEndpointUrl())
                        && SecurityPolicy.None.getUri().equals(candidate.getSecurityPolicyUri())
                        && candidate.getSecurityMode() == MessageSecurityMode.None
                        && candidate.getUserIdentityTokens() != null && Arrays.stream(candidate.getUserIdentityTokens())
                        .anyMatch(token -> token.getTokenType() == UserTokenType.Anonymous))
                        .findFirst().orElseThrow(() -> new Failure(Reason.AUTH));
                var builder = new OpcUaClientConfigBuilder();
                builder.setEndpoint(endpoint);
                builder.setIdentityProvider(new AnonymousProvider());
                builder.setRequestTimeout(Unsigned.uint(target.remaining(3000)));
                client = OpcUaClient.create(builder.build());
                target.await(client.connectAsync());
                return Stage.SESSION;
            }

            @Override
            public Sample read(DataPoint point) throws Exception {
                var value = client.readValue(0, TimestampsToReturn.Both, resolver.resolve(point, target.connection()));
                if (value == null) throw new Failure(Reason.PROTOCOL);
                var status = value.getStatusCode();
                var rejection = classify(status);
                if (rejection.isPresent()) throw new Failure(rejection.get());
                Quality quality = status == null ? Quality.UNKNOWN : status.isGood() ? Quality.GOOD
                        : status.isBad() ? Quality.BAD : Quality.UNCERTAIN;
                Long sourceAt = value.getSourceTime() == null ? null : value.getSourceTime().getJavaDate().getTime();
                return new Sample(value.getValue() == null ? null : value.getValue().getValue(), quality,
                        Source.RESPONSE, System.currentTimeMillis(), sourceAt);
            }

            @Override
            public List<String> browse(String node) throws Exception {
                // 只向前浏览一个页面；不递归、不追随外部服务器或延续点，会话结束时一并释放。
                var description = new BrowseDescription(NodeId.parse(node), BrowseDirection.Forward,
                        new NodeId(0, 33), true, Unsigned.uint(0), Unsigned.uint(0));
                var response = target.await(client.browseAsync(null, Unsigned.uint(16), List.of(description)));
                var results = response.getResults();
                if (results == null || results.length != 1 || results[0] == null || results[0].getStatusCode() == null) {
                    throw new Failure(Reason.PROTOCOL);
                }
                var status = results[0].getStatusCode();
                if (!status.isGood()) throw new Failure(classify(status).orElse(Reason.PROTOCOL));
                var references = results[0].getReferences();
                if (references == null) return List.of();
                if (references.length > 16) throw new Failure(Reason.TOO_LARGE);
                List<String> nodes = new ArrayList<>();
                for (var reference : references) {
                    if (reference == null || reference.getNodeId() == null || !reference.getNodeId().isLocal()) continue;
                    reference.getNodeId().toNodeId(client.getNamespaceTable()).map(NodeId::toParseableString)
                            .filter(id -> id.length() <= 160).ifPresent(nodes::add);
                }
                return List.copyOf(nodes);
            }

            @Override
            public void close() throws Exception {
                if (client != null) client.disconnectAsync().get(3, java.util.concurrent.TimeUnit.SECONDS);
            }
        };
    }
}
