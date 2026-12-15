package com.wangbin.collector.core.report.downlink;


import com.wangbin.collector.common.constant.CommonMapKeys;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wangbin.collector.common.constant.MessageConstant;
import com.wangbin.collector.common.domain.cloud.CloudDeviceIdentity;
import com.wangbin.collector.core.cloud.ota.CloudOtaService;
import com.wangbin.collector.core.cloud.protocol.CloudProtocolAdapter;
import com.wangbin.collector.core.cloud.protocol.CloudProtocolAdapterRegistry;
import com.wangbin.collector.core.cloud.protocol.CloudProtocolMessage;
import com.wangbin.collector.core.cloud.protocol.alink.codec.AlinkMessageEnvelope;
import com.wangbin.collector.core.cloud.protocol.alink.codec.AlinkPayloadDecoder;
import com.wangbin.collector.core.cloud.service.CloudDeviceIdentityService;
import com.wangbin.collector.core.cloud.topology.CloudTopologyService;
import com.wangbin.collector.core.config.manager.ConfigSyncService;
import com.wangbin.collector.core.config.persistence.OperationJournal;
import com.wangbin.collector.core.config.persistence.SqliteConfigService;
import org.springframework.beans.factory.ObjectProvider;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 处理统一 MQTT 上报连接收到的平台下行消息。
 */
@Slf4j
@Service
public class MqttDownlinkService {

    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private static final List<String> CONFIG_PUSH_TYPES = List.of(
            "device", "points", "connection", "collection", "all"
    );
    private static final List<String> RESERVED_KEYS = List.of(
            "id", "messageId", "version", "method", "deviceId", "deviceName",
            "productKey", "timestamp", "shadowVersion", "expectedVersion", "source"
    );

    private final ObjectProvider<SqliteConfigService> controlAudit;
    private final ObjectMapper objectMapper;
    private final ConfigSyncService configSyncService;
    private final CloudDeviceIdentityService cloudDeviceIdentityService;
    @Nullable
    private final AlinkPayloadDecoder alinkPayloadDecoder;
    @Nullable
    private final CloudTopologyService cloudTopologyService;
    @Nullable
    private final CloudOtaService cloudOtaService;
    @Nullable
    private final CloudProtocolAdapterRegistry cloudProtocolAdapters;

    /**
     * 创建 MQTT 下行服务。
     */
    public MqttDownlinkService(ObjectMapper objectMapper,
                               ObjectProvider<SqliteConfigService> controlAudit,
                               ConfigSyncService configSyncService,
                               CloudDeviceIdentityService cloudDeviceIdentityService,
                               @Nullable AlinkPayloadDecoder alinkPayloadDecoder,
                               @Nullable CloudTopologyService cloudTopologyService,
                               @Nullable CloudOtaService cloudOtaService,
                               @Nullable CloudProtocolAdapterRegistry cloudProtocolAdapters) {
        this.controlAudit = controlAudit;
        this.objectMapper = objectMapper;
        this.configSyncService = configSyncService;
        this.cloudDeviceIdentityService = cloudDeviceIdentityService;
        this.alinkPayloadDecoder = alinkPayloadDecoder;
        this.cloudTopologyService = cloudTopologyService;
        this.cloudOtaService = cloudOtaService;
        this.cloudProtocolAdapters = cloudProtocolAdapters;
    }

    /**
     * 处理当前业务流程。
     */
    public MqttDownlinkResult handle(String topic, byte[] payload) {
        return handle(topic, payload, null);
    }

    /**
     * 处理当前业务流程。
     */
    public MqttDownlinkResult handle(String topic, byte[] payload, String cloudProvider) {
        if (payload == null || payload.length == 0) {
            return MqttDownlinkResult.of(null, null, null, 400, "empty payload", Map.of("topic", topic));
        }

        CloudProtocolMessage envelope = decodeCloud(topic, payload, cloudProvider);
        JsonNode root;
        try {
            root = envelope != null ? envelope.payload() : objectMapper.readTree(payload);
        } catch (Exception e) {
            return MqttDownlinkResult.of(null, null, null, 400, "invalid json payload", Map.of("topic", topic));
        }

        String method = envelope != null && StringUtils.hasText(envelope.method())
                ? envelope.method()
                : resolveMethod(root, topic);
        String messageId = envelope != null && StringUtils.hasText(envelope.id())
                ? envelope.id()
                : resolveMessageId(root);
        // 报文声明不能把控制主题改派到其他具有副作用的入口。
        String topicMethod = topic == null || topic.endsWith("_reply") ? null : resolveMethod(null, topic);
        if (controlMethod(topicMethod)) return denyControl(messageId, topicMethod);
        if (!StringUtils.hasText(method)) {
            return MqttDownlinkResult.of(messageId, null, null, 400, "missing method", Map.of("topic", topic));
        }
        return switch (method) {
            // 云消息没有当前运维主体和一次性确认；在写影子或调用设备前拒绝，不接受报文自报授权。
            case MessageConstant.MESSAGE_TYPE_PROPERTY_SET, MessageConstant.MESSAGE_TYPE_SERVICE_INVOKE ->
                    denyControl(messageId, method);
            case MessageConstant.MESSAGE_TYPE_CONFIG_PUSH -> handleConfigPush(topic, root, messageId, method);
            case MessageConstant.MESSAGE_TYPE_OTA_UPGRADE -> handleOtaUpgrade(topic, root, messageId, method);
            case MessageConstant.MESSAGE_TYPE_TOPO_CHANGE -> handleTopology(topic, root, messageId, method);
            default -> {
                log.trace("忽略非下行命令 MQTT 消息 method={} 主题={}", method, topic);
                yield MqttDownlinkResult.ignored(method);
            }
        };
    }

    private boolean controlMethod(String method) {
        return MessageConstant.MESSAGE_TYPE_PROPERTY_SET.equals(method)
                || MessageConstant.MESSAGE_TYPE_SERVICE_INVOKE.equals(method);
    }

    /** 不信任下行报文中的操作者、设备或关联号。审计不可用也必须拒绝控制。 */
    private MqttDownlinkResult denyControl(String messageId, String method) {
        String action = MessageConstant.MESSAGE_TYPE_PROPERTY_SET.equals(method)
                ? "MQTT.PROPERTY_SET" : "MQTT.SERVICE_INVOKE";
        try {
            OperationJournal.Identity identity = new OperationJournal.Identity(UUID.randomUUID().toString(),
                    "UNAUTHENTICATED", "MQTT");
            controlAudit.getObject().recordOperation(identity, null, action, OperationJournal.Result.REJECTED);
        } catch (RuntimeException unavailable) {
            log.warn("已拒绝未授权 MQTT 控制，审计未确认：{}", action);
        }
        return MqttDownlinkResult.of(messageId, method, null, 403, "设备控制需要本地授权和操作确认", Map.of());
    }

    /**
     * 处理当前业务流程。
     */
    private MqttDownlinkResult handleConfigPush(String topic, JsonNode root, String messageId, String method) {
        String hintedDeviceId = resolveDeviceId(root, topic);
        String explicitDeviceId = resolveExplicitDeviceId(root);
        Map<String, Object> params = extractBusinessParams(root);
        String configType = resolveConfigPushType(root, params, hintedDeviceId);
        String deviceId = StringUtils.hasText(explicitDeviceId)
                ? explicitDeviceId
                : "all".equals(configType) ? null : hintedDeviceId;
        if (!CONFIG_PUSH_TYPES.contains(configType)) {
            return MqttDownlinkResult.of(messageId, method, deviceId, 400,
                    "unsupported configType", Map.of("configType", configType, "supportedTypes", CONFIG_PUSH_TYPES));
        }
        if (!"all".equals(configType) && !StringUtils.hasText(deviceId)) {
            return MqttDownlinkResult.of(messageId, method, null, 400,
                    "missing cloudTarget mapping", Map.of("configType", configType));
        }

        log.info("收到 MQTT 配置推送，设备={}, 配置类型={}", deviceId, configType);
        try {
            Map<String, Object> data = executeConfigPush(configType, deviceId);
            data.put(CommonMapKeys.TOPIC, topic);
            return MqttDownlinkResult.success(messageId, method, deviceId, data);
        } catch (Exception e) {
            return MqttDownlinkResult.of(messageId, method, deviceId, 500,
                    e.getMessage(), Map.of("configType", configType));
        }
    }

    /**
     * 处理当前业务流程。
     */
    private MqttDownlinkResult handleOtaUpgrade(String topic, JsonNode root, String messageId, String method) {
        String deviceId = resolveDeviceId(root, topic);
        JsonNode params = businessNode(root);
        Map<String, Object> data = cloudOtaService != null
                ? cloudOtaService.createTask(deviceId, params)
                : new LinkedHashMap<>();
        data.put(CommonMapKeys.TOPIC, topic);
        return MqttDownlinkResult.success(messageId, method, deviceId, data);
    }

    /**
     * 处理当前业务流程。
     */
    private MqttDownlinkResult handleTopology(String topic, JsonNode root, String messageId, String method) {
        CloudDeviceIdentity gateway = resolveCloudIdentity(root, topic);
        JsonNode params = businessNode(root);
        Map<String, Object> data;
        if (cloudTopologyService == null) {
            data = new LinkedHashMap<>();
            data.put(CommonMapKeys.TOPIC, topic);
            data.put("gateway", gateway.valid() ? gateway.key() : null);
        } else {
            data = cloudTopologyService.applyChange(gateway, params);
        }
        String deviceId = resolveDeviceId(root, topic);
        return MqttDownlinkResult.success(messageId, method, deviceId, data);
    }

    /**
     * 执行当前业务逻辑。
     */
    private JsonNode businessNode(JsonNode root) {
        JsonNode params = root != null ? root.get(MessageConstant.FIELD_PARAMS) : null;
        return params != null && !params.isNull() ? params : root;
    }

    /**
     * 解析或转换业务数据。
     */
    private CloudProtocolMessage decodeCloud(String topic, byte[] payload, String cloudProvider) {
        if (cloudProtocolAdapters != null) {
            try {
                CloudProtocolAdapter adapter = cloudProtocolAdapters.resolve(cloudProvider);
                return adapter.decode(topic, payload);
            } catch (Exception e) {
                log.debug("云协议适配器解码失败，回退到兼容解析，异常类别={}", e.getClass().getSimpleName());
            }
        }
        if (alinkPayloadDecoder == null) {
            return null;
        }
        try {
            AlinkMessageEnvelope envelope = alinkPayloadDecoder.decode(topic, payload);
            return new CloudProtocolMessage(
                    envelope.id(),
                    envelope.version(),
                    envelope.method() != null ? envelope.method().method() : null,
                    envelope.identity(),
                    envelope.payload(),
                    envelope.params());
        } catch (Exception e) {
            log.debug("Alink 解码失败，回退到兼容解析，异常类别={}", e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 解析或转换业务数据。
     */
    private CloudDeviceIdentity resolveCloudIdentity(JsonNode root, String topic) {
        String productKey = firstText(root, MessageConstant.FIELD_PRODUCT_KEY, "pk");
        String deviceName = firstText(root, MessageConstant.FIELD_DEVICE_NAME, "dn");
        if (StringUtils.hasText(productKey) && StringUtils.hasText(deviceName)) {
            return CloudDeviceIdentity.of(productKey, deviceName);
        }
        String[] segments = topic == null ? new String[0] : topic.replace('\\', '/').split("/");
        for (int i = 0; i < segments.length; i++) {
            if ("sys".equals(segments[i]) && i + 2 < segments.length) {
                return CloudDeviceIdentity.of(segments[i + 1], segments[i + 2]);
            }
        }
        return CloudDeviceIdentity.of(productKey, deviceName);
    }
    /**
     * 处理当前业务流程。
     */
    private Map<String, Object> executeConfigPush(String configType, String deviceId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("configType", configType);
        if (StringUtils.hasText(deviceId)) {
            data.put(CommonMapKeys.DEVICE_ID, deviceId);
        }

        if ("all".equals(configType)) {
            if (StringUtils.hasText(deviceId)) {
                configSyncService.notifyConfigUpdate("device", deviceId);
                configSyncService.notifyConfigUpdate("points", deviceId);
                configSyncService.notifyConfigUpdate("connection", deviceId);
                data.put(CommonMapKeys.MODE, "device-bundle");
                data.put("triggeredTypes", List.of("device", "points", "connection"));
            } else {
                configSyncService.triggerManualSync();
                data.put(CommonMapKeys.MODE, "global-sync");
                data.put("triggeredTypes", List.of("all"));
            }
            return data;
        }

        configSyncService.notifyConfigUpdate(configType, deviceId);
        data.put(CommonMapKeys.MODE, "incremental");
        data.put("triggeredTypes", List.of(configType));
        return data;
    }

    /**
     * 解析或转换业务数据。
     */
    private String resolveConfigPushType(JsonNode root, Map<String, Object> params, String deviceId) {
        String configType = firstText(root, "configType", "type", "scope", "syncType");
        if (!StringUtils.hasText(configType)) {
            configType = firstString(params, "configType", "type", "scope", "syncType");
        }
        if (!StringUtils.hasText(configType)) {
            return StringUtils.hasText(deviceId) ? "collection" : "all";
        }
        return normalizeConfigPushType(configType);
    }

    /**
     * 解析或转换业务数据。
     */
    private String normalizeConfigPushType(String configType) {
        String normalized = normalize(configType).replace('-', '_');
        return switch (normalized) {
            case "point" -> "points";
            case "full", "global", "full_sync", "global_sync" -> "all";
            default -> normalized;
        };
    }

    /**
     * 解析或转换业务数据。
     */
    private String resolveExplicitDeviceId(JsonNode root) {
        CloudDeviceIdentity identity = resolveCloudIdentity(root, null);
        String mappedByCloud = cloudDeviceIdentityService.resolveLocalDeviceId(identity);
        if (StringUtils.hasText(mappedByCloud)) {
            return mappedByCloud;
        }
        String direct = firstText(root, "deviceId");
        if (StringUtils.hasText(direct)) {
            return direct;
        }

        JsonNode params = root.get(MessageConstant.FIELD_PARAMS);
        if (params != null && params.isObject()) {
            String fromParams = firstText(params, "deviceId");
            if (StringUtils.hasText(fromParams)) {
                return fromParams;
            }
        }
        return null;
    }

    /**
     * 解析或转换业务数据。
     */
    private String resolveDeviceId(JsonNode root, String topic) {
        CloudDeviceIdentity identity = resolveCloudIdentity(root, topic);
        String mappedByCloud = cloudDeviceIdentityService.resolveLocalDeviceId(identity);
        if (StringUtils.hasText(mappedByCloud)) {
            return mappedByCloud;
        }

        String direct = firstText(root, "deviceId");
        if (StringUtils.hasText(direct)) {
            return direct;
        }

        JsonNode params = root.get(MessageConstant.FIELD_PARAMS);
        if (params != null && params.isObject()) {
            String fromParams = firstText(params, "deviceId");
            if (StringUtils.hasText(fromParams)) {
                return fromParams;
            }
        }
        return null;
    }

    /**
     * 解析或转换业务数据。
     */
    private String resolveMethod(JsonNode root, String topic) {
        String method = firstText(root, MessageConstant.FIELD_METHOD);
        if (StringUtils.hasText(method)) {
            return method;
        }
        if (!StringUtils.hasText(topic)) {
            return null;
        }
        String normalizedTopic = topic.replace('\\', '/');
        if (normalizedTopic.contains("thing/property/set")) {
            return MessageConstant.MESSAGE_TYPE_PROPERTY_SET;
        }
        if (normalizedTopic.contains("thing/service/invoke")) {
            return MessageConstant.MESSAGE_TYPE_SERVICE_INVOKE;
        }
        if (normalizedTopic.contains("thing/config/push")) {
            return MessageConstant.MESSAGE_TYPE_CONFIG_PUSH;
        }
        if (normalizedTopic.contains("thing/ota/upgrade")) {
            return MessageConstant.MESSAGE_TYPE_OTA_UPGRADE;
        }
        if (normalizedTopic.contains("thing/topo/change")) {
            return MessageConstant.MESSAGE_TYPE_TOPO_CHANGE;
        }
        return null;
    }

    /**
     * 解析或转换业务数据。
     */
    private String resolveMessageId(JsonNode root) {
        return firstText(root, "id", MessageConstant.FIELD_MESSAGE_ID);
    }

    /**
     * 解析或转换业务数据。
     */
    private Map<String, Object> extractBusinessParams(JsonNode root) {
        JsonNode params = root.get(MessageConstant.FIELD_PARAMS);
        if (params != null && params.isObject()) {
            Map<String, Object> values = objectMapper.convertValue(params, MAP_TYPE);
            RESERVED_KEYS.forEach(values::remove);
            return values;
        }
        JsonNode properties = root.get("properties");
        if (properties != null && properties.isObject()) {
            Map<String, Object> values = objectMapper.convertValue(properties, MAP_TYPE);
            RESERVED_KEYS.forEach(values::remove);
            return values;
        }
        JsonNode desired = root.path("state").path("desired");
        if (desired.isObject()) {
            Map<String, Object> values = objectMapper.convertValue(desired, MAP_TYPE);
            RESERVED_KEYS.forEach(values::remove);
            return values;
        }

        Map<String, Object> direct = objectMapper.convertValue(root, MAP_TYPE);
        RESERVED_KEYS.forEach(direct::remove);
        return direct;
    }

    /**
     * 执行当前业务逻辑。
     */
    private String firstText(JsonNode node, String... fields) {
        if (node == null) {
            return null;
        }
        for (String field : fields) {
            JsonNode value = node.get(field);
            if (value != null && !value.isNull()) {
                String text = value.asText(null);
                if (StringUtils.hasText(text)) {
                    return text;
                }
            }
        }
        return null;
    }

    /**
     * 执行当前业务逻辑。
     */
    private String firstString(Map<String, Object> map, String... fields) {
        if (map == null) {
            return null;
        }
        for (String field : fields) {
            Object value = map.get(field);
            if (value != null && StringUtils.hasText(String.valueOf(value))) {
                return String.valueOf(value);
            }
        }
        return null;
    }

    /**
     * 解析或转换业务数据。
     */
    private String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * 创建并返回业务对象。
     */
    public byte[] buildResponsePayload(MqttDownlinkResult result) {
        try {
            return objectMapper.writeValueAsBytes(result.toResponseBody());
        } catch (Exception e) {
            String fallback = "{\"code\":500,\"msg\":\"build response failed\"}";
            return fallback.getBytes(StandardCharsets.UTF_8);
        }
    }
}
