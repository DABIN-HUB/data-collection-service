package com.wangbin.collector.core.config.protocol;

import com.wangbin.collector.core.collector.protocol.mqtt.MqttCollector;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * MQTT 协议元数据提供者。
 */
@Component
@Order(130)
public class MqttProtocolDescriptorProvider implements ProtocolDescriptorProvider {

    @Override
    public void register(ProtocolDescriptorRegistry registry) {
        LegacyProtocolAlias ssl = LegacyProtocolAlias.MQTT_SSL;
        registry.registerPrimary(new ProtocolBatchPolicy(30, 50, 50, 50), registry.descriptor(ssl.primaryCode(), "MQTT",
                "MQTT 默认使用 SUBSCRIPTION 接收实时遥测；显式旧 SUBSCRIBE 保持兼容，POLLING 仅读取已接收缓存。",
                List.of(ssl.alias()), MqttCollector.class, "MQTT", 1883,
                ProtocolAddressingMode.SYMBOLIC,
                true, true, true,
                List.of("devices/${deviceId}/temperature", "factory/line1/+/status"),
                registry.fields(
                        registry.field("url", "string", "Broker URL (canonical)", false, "", null, "connection"),
                        registry.field("brokerUrl", "string", "Broker URL (legacy alias)", false, "", null, "connection"),
                        registry.field("host", "string", "Broker host (fallback)", false, "", null, "connection"),
                        registry.field("port", "number", "Broker port", false, "1883", null, "connection"),
                        registry.field("clientId", "string", "Client ID (blank = device-scoped generated ID)", false, "", null, "connection"),
                        registry.field("version", "select", "MQTT version", true, "v5", List.of("v5", "v3"), "connection"),
                        registry.field("username", "string", "Username", false, "", null, "security"),
                        registry.field("password", "password", "Password", false, "", null, "security"),
                        registry.field("sslEnabled", "boolean", "Enable SSL", false, "false",
                                List.of("true", "false"), "security"),
                        registry.field("subscribeTopics", "string", "Default subscribe topics", false,
                                "devices/${deviceId}/#", null, "topic"),
                        registry.field("subscribeQos", "select", "Default subscribe QoS", false, "1",
                                List.of("0", "1", "2"), "topic"),
                        registry.field("publishTopic", "string", "Default publish topic", false,
                                "devices/${deviceId}/data", null, "topic"),
                        registry.field("publishQos", "select", "Publish QoS", false, "1",
                                List.of("0", "1", "2"), "topic"),
                        registry.field("retained", "boolean", "Retained publish flag", false, "false",
                                List.of("true", "false"), "topic"),
                        registry.field("cleanSession", "boolean", "Clean session", false, "true",
                                List.of("true", "false"), "advanced"),
                        registry.field("autoReconnect", "boolean", "Framework-managed reconnect (Paho auto reconnect disabled)", false, "true",
                                List.of("true", "false"), "advanced"),
                        registry.field("insecureSkipVerify", "boolean", "Skip MQTT TLS certificate verification (unsafe)", false, "false",
                                List.of("true", "false"), "security"),
                        registry.field("connectTimeout", "number", "Connect timeout (ms)", false, "10000", null, "advanced"),
                        registry.field("heartbeatInterval", "number", "Heartbeat interval (ms)", false, "60000", null, "advanced"),
                        registry.field("readTimeout", "number", "Read timeout (ms)", false, "5000", null, "advanced"),
                        registry.field("sessionExpiryInterval", "number", "Session expiry interval (s)", false, "86400", null, "advanced"),
                        registry.field("receiveMaximum", "number", "Receive maximum", false, "65535", null, "advanced"),
                        registry.field("willTopic", "string", "Will topic", false, "", null, "topic"),
                        registry.field("willMessage", "string", "Will message", false, "", null, "topic"),
                        registry.field("willQos", "select", "Will QoS", false, "0",
                                List.of("0", "1", "2"), "topic"),
                        registry.field("willRetained", "boolean", "Will retained flag", false, "false",
                                List.of("true", "false"), "topic"),
                        registry.field("authTopic", "string", "Auth topic", false, "", null, "security"),
                        registry.field("messageProperties", "object", "MQTT v5 message properties", false, "{}", null, "advanced"),
                        registry.field("maxPendingMessages", "number", "Max pending messages", false, "5000", null, "advanced"),
                        registry.field("dispatchBatchSize", "number", "Dispatch batch size", false, "1", null, "advanced"),
                        registry.field("dispatchFlushInterval", "number", "Dispatch flush interval (ms)", false, "0", null, "advanced"),
                        registry.field("overflowStrategy", "select", "Overflow strategy", false, "BLOCK",
                                List.of("BLOCK", "DROP_LATEST", "DROP_OLDEST"), "advanced"),
                        registry.field("productKey", "string", "Product key", false, "", null, "security"),
                        registry.field("deviceSecret", "password", "Device secret", false, "", null, "security"),
                        registry.field("authParams", "object", "Extended auth params", false, "{}", null, "security")))
                .withPointFields(pointFields(registry))
                .withCapabilities(new ProtocolCapabilities(
                        "Eclipse Paho", "1.2.5",
                        "代理地址、协议版本、主题权限及 TLS 设置须匹配",
                        "轮询只读已接收的缓存，不主动拉取消息",
                        "批量返回已有主题样本，不代表新数据",
                        "发布主题不能含通配符；发送不代表设备执行",
                        "按主题过滤并解析推送，需代理授权订阅",
                        "未提供通用浏览入口",
                        "发布、订阅、退订和状态查询",
                        PathPointAddressPlanner.MQTT,
                        "独立订阅精确主题，保留消息不代表实时新值。", false)));

        registry.registerAlias(ssl.alias(), ssl.primaryCode(), cfg -> {
            cfg.setSslEnabled(true);
            ProtocolDescriptorRegistry.applyDefaultPort(cfg, 8883);
            if (cfg.getUrl() != null) {
                cfg.setUrl(toSecureScheme(cfg.getUrl()));
            }
            Map<String, Object> ext = cfg.getExtJson();
            if (ext == null) {
                ext = new LinkedHashMap<>();
                cfg.setExtJson(ext);
            }
            if (ext.get("brokerUrl") instanceof String brokerUrl) {
                ext.put("brokerUrl", toSecureScheme(brokerUrl));
            }
        });
    }

    private String toSecureScheme(String brokerUrl) {
        int separator = brokerUrl.indexOf("://");
        if (separator <= 0) {
            return brokerUrl;
        }
        String scheme = brokerUrl.substring(0, separator);
        String secureScheme = switch (scheme.toLowerCase(Locale.ROOT)) {
            case "tcp" -> "ssl";
            case "ws" -> "wss";
            default -> scheme;
        };
        return secureScheme + brokerUrl.substring(separator);
    }

    private List<ProtocolFieldConfig> pointFields(ProtocolDescriptorRegistry registry) {
        return List.of(
                registry.pointField("collectionMode", "select", "采集模式", false, "SUBSCRIPTION",
                        List.of("SUBSCRIPTION", "SUBSCRIBE", "POLLING"), "默认 SUBSCRIPTION 接收推送；显式旧 SUBSCRIBE 保持兼容；POLLING 不主动查询 Broker。", null),
                registry.pointField("additionalConfig.topic", "string", "Topic", false, "",
                        Collections.emptyList(), "MQTT subscribe filter (exact, + or #). SUBSCRIBE receives telemetry; POLLING reads only the last received cache.", null),
                registry.pointField("additionalConfig.writeTopic", "string", "Write topic", false, "",
                        Collections.emptyList(), "MQTT topic used for point writes or command publishes.", null),
                registry.pointField("additionalConfig.qos", "select", "QoS", false, "",
                        List.of("0", "1", "2"), "MQTT quality of service level.", null),
                registry.pointField("additionalConfig.retain", "boolean", "Retain", false, "",
                        List.of("true", "false"), "Whether writes or publishes should use MQTT retain.", null),
                registry.pointField("additionalConfig.jsonPath", "string", "JSONPath", false, "",
                        Collections.emptyList(), "Path used to extract the target value from a JSON payload.", null),
                registry.pointField("additionalConfig.payloadEncoding", "select", "Payload encoding", false, "",
                        List.of("JSON", "PLAIN_TEXT", "BASE64", "HEX"), "JSON parses scalar/{value} and optional JSONPath; PLAIN_TEXT decodes charset; BASE64/HEX decode text to bytes first. Unset preserves legacy scalar/{value}/plain-text compatibility.", null),
                registry.pointField("additionalConfig.charset", "string", "Charset", false, "UTF-8",
                        Collections.emptyList(), "Charset used for text payload decoding.", null),
                registry.pointField("additionalConfig.publishTemplate", "textarea", "Publish template", false, "",
                        Collections.emptyList(), "Template used to build MQTT payloads for point writes.", null)
        );
    }
}
