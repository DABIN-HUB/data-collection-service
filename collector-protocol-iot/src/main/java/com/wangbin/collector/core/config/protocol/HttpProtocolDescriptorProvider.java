package com.wangbin.collector.core.config.protocol;

import com.wangbin.collector.core.collector.protocol.http.HttpCollector;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * HTTP 协议元数据提供者。
 */
@Component
@Order(180)
public class HttpProtocolDescriptorProvider implements ProtocolDescriptorProvider {

    @Override
    public void register(ProtocolDescriptorRegistry registry) {
        registry.registerPrimary(new ProtocolBatchPolicy(50, 100, 100, 50), registry.descriptor("HTTP", "HTTP",
                "HTTP polling and request based collection.",
                List.of("HTTPS"), HttpCollector.class, "HTTP", 80,
                ProtocolAddressingMode.SYMBOLIC,
                true, true, false,
                List.of("/api/data", "http://device.local/status"),
                registry.fields(
                        registry.field("url", "string", "HTTP base URL", false, "http://127.0.0.1:8080", null, "connection"),
                        registry.field("host", "string", "Host", false, "127.0.0.1", null, "connection"),
                        registry.field("port", "number", "Port", false, "8080", null, "connection"),
                        registry.field("sslEnabled", "boolean", "Enable HTTPS", false, "false",
                                List.of("true", "false"), "security"),
                        registry.field("insecureSkipVerify", "boolean", "显式跳过 HTTPS 服务端证书校验（不安全）", false, "false",
                                List.of("true", "false"), "security"),
                        registry.field("path", "string", "DIRECT 相对请求路径（url 可含基础路径；完整 URL 留空）；旧 apiPrefix 仅兼容读取", false, "", null, "request"),
                        registry.field("method", "select", "请求方法（直接读取一般使用 GET）", false, "POST",
                                List.of("GET", "POST", "PUT", "DELETE", "HEAD"), "request"),
                        registry.field("requestMode", "select", "请求模式（直接读取选 DIRECT，历史配置保留 AUTO_COMPAT）", false, "AUTO_COMPAT",
                                List.of("AUTO_COMPAT", "ENVELOPE", "DIRECT"), "request"),
                        registry.field("headers", "object", "Request headers", false, "{}", null, "request"),
                        registry.field("queryParams", "object", "Query parameters", false, "{}", null, "request"),
                        registry.field("sendEndpoint", "string", "Send endpoint", false, "/api/data", null, "request"),
                        registry.field("receiveEndpoint", "string", "Receive endpoint", false, "/api/receive", null, "request"),
                        registry.field("receiveMethod", "select", "Receive method", false, "GET",
                                List.of("GET", "POST", "PUT", "DELETE", "HEAD"), "request"),
                        registry.field("writeEndpoint", "string", "DIRECT 写入端点（写入时必填）", false, "", null, "request"),
                        registry.field("writeMethod", "select", "DIRECT 写入方法", false, "POST",
                                List.of("GET", "POST", "PUT", "DELETE", "HEAD"), "request"),
                        registry.field("writeAckMode", "select", "RESPONSE=明确成功 ACK；HTTP_2XX=空响应仅表示已接收", false, "RESPONSE",
                                List.of("RESPONSE", "HTTP_2XX"), "response"),
                        registry.field("healthCheckPath", "string", "可选连接探测路径（空值不探测）", false, "", null, "advanced"),
                        registry.field("heartbeatEndpoint", "string", "可选心跳路径（空值不发请求）", false, "", null, "advanced"),
                        registry.field("username", "string", "Username", false, "", null, "security"),
                        registry.field("password", "password", "Password", false, "", null, "security"),
                        registry.field("authToken", "password", "Bearer token", false, "", null, "security"),
                        registry.field("authEndpoint", "string", "Auth endpoint", false, "/api/auth", null, "security"),
                        registry.field("authMethod", "select", "Auth method", false, "POST",
                                List.of("GET", "POST", "PUT", "DELETE", "HEAD"), "security"),
                        registry.field("proxyHost", "string", "Proxy host", false, "", null, "advanced"),
                        registry.field("proxyPort", "number", "Proxy port (required with proxyHost)", false, "", null, "advanced"),
                        registry.field("deviceSecret", "password", "Device secret", false, "", null, "security"),
                        registry.field("authParams", "object", "Extended auth params", false, "{}", null, "security"),
                        registry.field("connectTimeout", "number", "Connect timeout (ms)", false, "10000", null, "advanced"),
                        registry.field("readTimeout", "number", "Read timeout (ms)", false, "5000", null, "advanced"),
                        registry.field("responseMode", "select", "响应提取模式（点位数组选择 POINT_ARRAY）", false, "RAW",
                                List.of("RAW", "JSON_PATH", "POINT_ARRAY"), "response"),
                        registry.field("responsePath", "string", "JSONPath 响应路径", false, "$.value", null, "response"),
                        registry.field("responseArrayPath", "string", "点位数组路径，例如 $.points", false, "$.points", null, "response"),
                        registry.field("responseKeyField", "string", "数组点位键字段，例如 name", false, "name", null, "response"),
                        registry.field("responseValueField", "string", "数组点位值字段，例如 value", false, "value", null, "response")))
                .withPointFields(List.of(
                        registry.pointField("additionalConfig.responseKey", "string", "响应点位键", false, "",
                                List.of(), "当 HTTP 响应的点位键与 address/pointCode/pointId 不同时显式填写；POINT_ARRAY 模式匹配数组元素的 responseKeyField。", null)))
                .withCapabilities(new ProtocolCapabilities(
                        "JDK HttpClient", "JDK 17 基线",
                        "基础 URL、请求模式、路径和鉴权须与对端匹配",
                        "按响应模式和映射键取值，地址不必然是请求端点",
                        "一次请求映射多点，需对端返回匹配的键",
                        "直接模式须指定写端点，按对端响应判断",
                        "仅支持请求读取，未提供原生订阅",
                        "未提供通用浏览入口",
                        "由对端解释命令；仅已发送不代表执行成功",
                        PathPointAddressPlanner.HTTP,
                        "每批只发一次直接 GET，以响应字段路径取值。", false)));

        registry.registerAlias("HTTPS", "HTTP", cfg -> {
            cfg.setSslEnabled(true);
            ProtocolDescriptorRegistry.applyDefaultPort(cfg, 443);
        });
    }
}
