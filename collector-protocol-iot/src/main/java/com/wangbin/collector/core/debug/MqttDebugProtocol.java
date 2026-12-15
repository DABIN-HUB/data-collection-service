package com.wangbin.collector.core.debug;

import com.wangbin.collector.common.constant.ProtocolConstant;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.domain.entity.DeviceConnection;
import com.wangbin.collector.core.connection.adapter.MqttConnectionAdapter;
import com.wangbin.collector.core.connection.adapter.MqttReceivedMessage;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.mqttv5.common.packet.MqttReturnCode;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/** 仅订阅已授权的精确主题，独立短会话，不设置遗嘱、发布或恢复生产订阅。 */
@Component
public final class MqttDebugProtocol implements DebugProtocol {
    @Override
    public String protocol() {
        return ProtocolConstant.PROTOCOL_MQTT;
    }

    @Override
    public void configure(URI uri, Map<String, String> options, DeviceConnection config) {
        if (!Set.of("tcp", "ssl").contains(uri.getScheme()) || !uri.getRawPath().isEmpty()
                || !options.keySet().equals(Set.of("version")) || !Set.of("v3", "v5").contains(options.get("version"))) {
            throw new IllegalArgumentException();
        }
        Map<String, Object> ext = new LinkedHashMap<>(options);
        ext.put("cleanSession", true);
        config.setExtJson(ext);
        config.setSslEnabled("ssl".equals(uri.getScheme()));
        config.setUrl(uri.toASCIIString());
        config.setClientId("dbg" + UUID.randomUUID().toString().replace("-", "").substring(0, 20));
        config.setMaxPendingMessages(4);
    }

    @Override
    public void validate(DataPoint point, DeviceConnection config) {
        if (!point.getAddress().matches("[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)*")
                || !Set.of("jsonPath").containsAll(point.getAdditionalConfig().keySet())) throw new IllegalArgumentException();
        String field = point.getAdditionalConfig("jsonPath");
        if (field != null) DebugScalar.validate(field);
    }

    @Override
    public java.util.Optional<Reason> driverReason(Throwable cause) {
        if (cause instanceof MqttException v3) {
            return switch (v3.getReasonCode()) {
                case MqttException.REASON_CODE_FAILED_AUTHENTICATION, MqttException.REASON_CODE_NOT_AUTHORIZED -> java.util.Optional.of(Reason.AUTH);
                case MqttException.REASON_CODE_CLIENT_TIMEOUT, MqttException.REASON_CODE_WRITE_TIMEOUT -> java.util.Optional.of(Reason.TIMEOUT);
                default -> java.util.Optional.empty();
            };
        }
        if (cause instanceof org.eclipse.paho.mqttv5.common.MqttException v5) {
            return switch (v5.getReasonCode()) {
                case MqttReturnCode.RETURN_CODE_BAD_USERNAME_OR_PASSWORD, MqttReturnCode.RETURN_CODE_BAD_AUTHENTICATION,
                        MqttReturnCode.RETURN_CODE_NOT_AUTHORIZED -> java.util.Optional.of(Reason.AUTH);
                case MqttReturnCode.RETURN_CODE_SERVER_BUSY, MqttReturnCode.RETURN_CODE_QUOTA_EXCEEDED -> java.util.Optional.of(Reason.BUSY);
                default -> java.util.Optional.empty();
            };
        }
        return java.util.Optional.empty();
    }

    @Override
    public Session session(Target target) {
        return new FactorySession<MqttConnectionAdapter>(target, MqttConnectionAdapter.class) {
            @Override
            public Stage connect() throws Exception {
                open();
                return Stage.SESSION;
            }

            @Override
            public Sample read(DataPoint point) throws Exception {
                String topic = point.getAddress();
                CompletableFuture<MqttReceivedMessage> first = new CompletableFuture<>();
                Consumer<MqttReceivedMessage> listener = message -> {
                    if (topic.equals(message.getTopic())) first.complete(message);
                };
                adapter.addMessageListener(listener);
                try {
                    target.remaining(3000);
                    adapter.subscribe(topic, 0);
                    int window = target.remaining(2500);
                    MqttReceivedMessage message;
                    try {
                        message = first.get(window, TimeUnit.MILLISECONDS);
                    } catch (TimeoutException quiet) {
                        target.remaining(1);
                        if (!adapter.isConnected()) throw new Failure(Reason.PROTOCOL);
                        throw new Failure(Reason.NO_EVENT);
                    }
                    Object raw = DebugScalar.select(DebugScalar.parse(message.getPayload()), point.getAdditionalConfig("jsonPath"));
                    return new Sample(raw, Quality.UNKNOWN, message.isRetained() ? Source.RETAINED : Source.EVENT,
                            message.getReceivedTime(), null);
                } finally {
                    first.cancel(false);
                    adapter.removeMessageListener(listener);
                    if (adapter.isSubscribed(topic)) adapter.unsubscribe(topic);
                }
            }
        };
    }
}
