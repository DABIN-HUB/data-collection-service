package com.wangbin.collector.core.config.loader;

import com.fasterxml.jackson.databind.JsonNode;
import com.wangbin.collector.common.constant.ProtocolConstant;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.domain.entity.DeviceConnection;
import com.wangbin.collector.common.domain.entity.DeviceInfo;
import com.wangbin.collector.core.config.model.ConfigSnapshot;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 将云端版本化全量快照转换为采集端领域模型。
 * 该解码器只接受快照白名单字段，拒绝归属、身份、版本和凭据边界不完整的响应。
 */
final class RemoteConfigSnapshotDecoder {
    private static final Set<String> SENSITIVE_FIELD_NAMES = Set.of(
            "password", "secret", "token", "authtoken", "clientsecret", "privatekey",
            "keystorepassword", "truststorepassword", "devicecredential", "credential",
            "apikey", "accesstoken", "authorization", "key", "certificate", "cert",
            "passphrase", "jwt", "username", "auth", "authparams", "accesskey", "secretkey");
    /** 地址中可能承载凭据的标记，不误拒短片段命中的普通路径。 */
    private static final Set<String> SENSITIVE_ENDPOINT_MARKERS = Set.of(
            "password", "secret", "token", "privatekey", "credential", "username", "authorization", "apikey", "accesskey");
    /** 版本化远端连接响应的字段白名单，不用于本地或文件加载。 */
    private static final Set<String> CONNECTION_FIELDS = Set.of(
            "id", "deviceId", "deviceName", "connectionType", "host", "port", "url", "connectTimeoutMs",
            "readTimeoutMs", "writeTimeoutMs", "retries", "remark", "extJson", "slaveId", "serialPort",
            "baudRate", "dataBits", "stopBits", "parity", "flowControl", "endpointUrl", "endpoint",
            "securityMode", "securityPolicy", "trustAllServerCert", "byteOrder", "localBindAddress",
            "interFrameDelay", "rts", "dtr", "echo");
    /** 能独立校验且安全离线还原的 OPC UA 扩展字段。 */
    private static final List<String> OPC_UA_FIELDS = List.of(
            "endpointUrl", "endpoint", "securityMode", "securityPolicy", "trustAllServerCert");
    /** 非 OPC UA 连接可以安全投影的标量扩展字段；未知字段不得进入本地 SQLite。 */
    private static final Set<String> SAFE_CONNECTION_EXTENSION_FIELDS = Set.of(
            "host", "port", "slaveId", "serialPort", "baudRate", "dataBits", "stopBits", "parity",
            "flowControl", "byteOrder", "localBindAddress", "interFrameDelay", "rts", "dtr", "echo");

    DecodedSnapshot decode(JsonNode root, String expectedServiceId) {
        if (root == null || !root.isObject()) {
            throw invalid("远端配置快照数据不是对象");
        }
        String serviceId = requiredText(root, "serviceId", "服务标识");
        if (!serviceId.equals(expectedServiceId)) {
            throw invalid("远端配置快照服务身份不匹配");
        }
        long snapshotVersion = requiredPositiveLong(root, "snapshotVersion", "快照版本");
        String sourceVersion = requiredText(root, "sourceVersion", "内容版本");
        JsonNode devicesNode = requiredArray(root, "devices", "设备列表");
        JsonNode connectionsNode = requiredArray(root, "connections", "连接列表");
        JsonNode pointsNode = requiredArray(root, "points", "点位列表");

        Map<String, DeviceInfo> devices = new LinkedHashMap<>();
        for (JsonNode node : devicesNode) {
            if (node == null || !node.isObject()) throw invalid("设备配置条目不合法");
            String deviceId = requiredText(node, "deviceId", "设备标识");
            if (devices.putIfAbsent(deviceId, toDevice(node, deviceId)) != null) {
                throw invalid("远端设备标识重复");
            }
        }

        Map<String, DeviceConnection> connections = new LinkedHashMap<>();
        for (JsonNode node : connectionsNode) {
            if (node == null || !node.isObject()) throw invalid("连接配置条目不合法");
            String deviceId = requiredText(node, "deviceId", "连接所属设备");
            DeviceInfo device = devices.get(deviceId);
            if (device == null || connections.putIfAbsent(deviceId, toConnection(node, device)) != null) {
                throw invalid("连接所属设备不存在或连接重复");
            }
        }
        if (connections.size() != devices.size()) {
            throw invalid("远端设备缺少连接配置");
        }
        connections.forEach((deviceId, connection) -> {
            DeviceInfo device = devices.get(deviceId);
            device.setConnectionType(connection.getConnectionType());
            device.setIpAddress(connection.getHost());
            device.setPort(connection.getPort());
        });

        Map<String, List<DataPoint>> points = new LinkedHashMap<>();
        devices.keySet().forEach(deviceId -> points.put(deviceId, new ArrayList<>()));
        Set<String> pointIds = new HashSet<>();
        for (JsonNode node : pointsNode) {
            if (node == null || !node.isObject()) throw invalid("点位配置条目不合法");
            String deviceId = requiredText(node, "deviceId", "点位所属设备");
            DeviceInfo device = devices.get(deviceId);
            if (device == null) throw invalid("点位所属设备不存在");
            DataPoint point = toPoint(node, deviceId, device.getDeviceName());
            if (!pointIds.add(point.getPointId())) throw invalid("远端点位标识重复");
            points.get(deviceId).add(point);
        }
        points.replaceAll((deviceId, values) -> List.copyOf(values));
        return new DecodedSnapshot(new ConfigSnapshot(devices, points, connections), sourceVersion, snapshotVersion);
    }

    private DeviceInfo toDevice(JsonNode node, String deviceId) {
        rejectSensitiveFields(node);
        DeviceInfo device = new DeviceInfo();
        device.setDeviceId(deviceId);
        device.setDeviceName(optionalText(node, "deviceName"));
        device.setDeviceAlias(optionalText(node, "deviceAlias"));
        device.setProtocolType(optionalText(node, "protocolType"));
        device.setCollectionInterval(optionalInt(node, "collectionIntervalMs"));
        device.setReportInterval(optionalInt(node, "reportIntervalS"));
        device.setRemark(optionalText(node, "remark"));
        device.setConfigSource("remote");
        device.setTemporaryConfig(false);
        return device;
    }

    private DeviceConnection toConnection(JsonNode node, DeviceInfo device) {
        rejectSensitiveFields(node);
        node.fieldNames().forEachRemaining(name -> {
            if (!CONNECTION_FIELDS.contains(name)) throw invalid("远端快照包含未知连接字段");
        });
        DeviceConnection connection = new DeviceConnection();
        connection.setId(optionalLong(node, "id"));
        connection.setConnectionId(optionalLong(node, "id") == null ? null : String.valueOf(optionalLong(node, "id")));
        connection.setDeviceId(device.getDeviceId());
        connection.setDeviceName(device.getDeviceName());
        connection.setConnectionType(optionalText(node, "connectionType"));
        connection.setHost(optionalText(node, "host"));
        connection.setPort(optionalInt(node, "port"));
        connection.setUrl(optionalText(node, "url"));
        connection.setConnectTimeout(optionalInt(node, "connectTimeoutMs"));
        connection.setReadTimeout(optionalInt(node, "readTimeoutMs"));
        connection.setWriteTimeout(optionalInt(node, "writeTimeoutMs"));
        connection.setRetries(optionalInt(node, "retries"));
        connection.setRemark(optionalText(node, "remark"));
        Map<String, Object> extension = objectMap(node.get("extJson"), "连接扩展配置");
        if (isOpcUa(device.getProtocolType()) || isOpcUa(connection.getConnectionType())) {
            validateOpcUaConnection(node, connection, extension);
        } else if (OPC_UA_FIELDS.stream().anyMatch(name -> node.hasNonNull(name) || extension.containsKey(name))) {
            throw invalid("远端快照包含不适用于该协议的 OPC UA 字段");
        } else {
            putExtension(extension, node, "slaveId");
            putExtension(extension, node, "serialPort");
            putExtension(extension, node, "baudRate");
            putExtension(extension, node, "dataBits");
            putExtension(extension, node, "stopBits");
            putExtension(extension, node, "parity");
            putExtension(extension, node, "flowControl");
            putExtension(extension, node, "byteOrder");
            putExtension(extension, node, "localBindAddress");
            putExtension(extension, node, "interFrameDelay");
            putExtension(extension, node, "rts");
            putExtension(extension, node, "dtr");
            putExtension(extension, node, "echo");
            validateSafeConnectionExtension(extension);
            mergeLegacyAddressFields(connection, extension);
        }
        rejectSensitive(extension);
        connection.setExtJson(extension);
        return connection;
    }

    /** 两种 wire 形状都映射到既有扩展键；不把旧扩展键搬到 url 或更改优先级。 */
    private void validateOpcUaConnection(JsonNode node, DeviceConnection connection, Map<String, Object> extension) {
        for (String name : SAFE_CONNECTION_EXTENSION_FIELDS) {
            if (!"host".equals(name) && !"port".equals(name) && node.hasNonNull(name)) {
                throw invalid("远端快照包含不适用于 OPC UA 的连接字段");
            }
        }
        if (extension.keySet().stream().anyMatch(name -> !OPC_UA_FIELDS.contains(name))) {
            throw invalid("远端快照包含未知 OPC UA 扩展字段");
        }
        for (String name : OPC_UA_FIELDS) {
            Object legacy = extension.get(name);
            Object typed = plainValue(node.get(name));
            validateOpcUaField(name, legacy);
            validateOpcUaField(name, typed);
            if (typed != null) {
                if (legacy != null && !legacy.equals(typed)) throw invalid("远端快照 OPC UA 字段冲突");
                extension.put(name, typed);
            }
        }
        if (node.hasNonNull("url") && !node.get("url").isTextual()) throw invalid("远端快照 OPC UA URL 不合法");
        if (connection.getUrl() != null && !connection.getUrl().isBlank()) validateOpcUaEndpoint(connection.getUrl());
        String host = connection.getHost();
        Integer port = connection.getPort();
        if (port != null && (port < 1 || port > 65535)) throw invalid("远端快照 OPC UA 端口不合法");
        if (node.hasNonNull("host") && !node.get("host").isTextual()) throw invalid("远端快照 OPC UA 主机不合法");
        if (host != null && !host.isBlank()) {
            int effectivePort = port == null ? ProtocolConstant.DEFAULT_OPC_UA_PORT : port;
            URI address = validateOpcUaEndpoint("opc.tcp://" + host + ":" + effectivePort);
            if (!host.equals(address.getHost())) throw invalid("远端快照 OPC UA 主机不合法");
        } else if ((connection.getUrl() == null || connection.getUrl().isBlank())
                && extension.get("endpointUrl") == null && extension.get("endpoint") == null) {
            throw invalid("远端快照缺少 OPC UA 端点");
        }
    }

    private void validateOpcUaField(String name, Object value) {
        if (value == null) return;
        if ("trustAllServerCert".equals(name)) {
            if (!Boolean.FALSE.equals(value)) throw invalid("远端快照 OPC UA 证书策略不受支持");
            return;
        }
        if (!(value instanceof String text) || text.isBlank()) throw invalid("远端快照 OPC UA 字段类型或值不合法");
        switch (name) {
            case "endpointUrl", "endpoint" -> validateOpcUaEndpoint(text);
            case "securityMode" -> {
                if (!Set.of("none", "anonymous", "securitynone").contains(text.toLowerCase(Locale.ROOT))) {
                    throw invalid("远端快照 OPC UA 安全模式无法离线配置");
                }
            }
            case "securityPolicy" -> {
                if (!"None".equalsIgnoreCase(text) && !"http://opcfoundation.org/UA/SecurityPolicy#None".equals(text)) {
                    throw invalid("远端快照 OPC UA 安全策略无法离线配置");
                }
            }
            default -> throw invalid("远端快照包含未知 OPC UA 字段");
        }
    }

    private URI validateOpcUaEndpoint(String value) {
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException ignored) {
            throw invalid("远端快照 OPC UA 端点不合法");
        }
        String path = uri.getPath();
        if (!"opc.tcp".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || uri.getPort() == 0 || uri.getPort() > 65535 || uri.getRawAuthority().endsWith(":")
                || (path != null && SENSITIVE_ENDPOINT_MARKERS.stream().anyMatch(
                        path.replace("_", "").replace("-", "").toLowerCase(Locale.ROOT)::contains))) {
            throw invalid("远端快照 OPC UA 端点不合法");
        }
        return uri;
    }

    private boolean isOpcUa(String type) {
        if (type == null) return false;
        return switch (type.trim().toUpperCase(Locale.ROOT).replace('-', '_')) {
            case "OPC_UA", "OPCUA", "OPC_UA_MILO", "OPCUA_MILO", "OPC_UA_PLC4X", "OPCUA_PLC4X" -> true;
            default -> false;
        };
    }

    private DataPoint toPoint(JsonNode node, String deviceId, String deviceName) {
        rejectSensitiveFields(node);
        DataPoint point = new DataPoint();
        point.setId(optionalLong(node, "id"));
        point.setDeviceId(deviceId);
        point.setDeviceName(deviceName);
        point.setPointId(requiredText(node, "pointId", "点位标识"));
        point.setPointCode(optionalText(node, "pointCode"));
        point.setPointName(optionalText(node, "pointName"));
        point.setUnitId(optionalInt(node, "unitId"));
        point.setAddress(requiredText(node, "address", "点位地址"));
        point.setDataType(requiredText(node, "dataType", "点位数据类型"));
        point.setReadWrite(optionalText(node, "readWriter"));
        point.setCollectionMode(optionalText(node, "collectionMode"));
        point.setStatus(optionalInt(node, "status"));
        point.setBaseCollectionInterval(optionalLong(node, "baseCollectionInterval"));
        point.setMinCollectionInterval(optionalLong(node, "minCollectionInterval"));
        point.setMaxCollectionInterval(optionalLong(node, "maxCollectionInterval"));
        point.setPointChangeThreshold(optionalDouble(node, "pointChangeThreshold"));
        point.setMinValue(optionalDouble(node, "minValue"));
        point.setMaxValue(optionalDouble(node, "maxValue"));
        point.setUnit(optionalText(node, "unit"));
        point.setPriority(optionalInt(node, "priority"));
        point.setCacheEnabled(optionalInt(node, "cacheEnabled"));
        point.setCacheDuration(optionalInt(node, "cacheDuration"));
        point.setAlarmEnabled(optionalInt(node, "alarmEnabled"));
        point.setAlarmRule(optionalText(node, "alarmRule"));
        point.setAdditionalConfig(objectMap(node.get("additionalConfig"), "点位扩展配置"));
        point.setRemark(optionalText(node, "remark"));
        rejectSensitive(point.getAdditionalConfig());
        return point;
    }

    private void putExtension(Map<String, Object> target, JsonNode node, String name) {
        if (node.hasNonNull(name)) {
            Object value = plainValue(node.get(name));
            validateSafeConnectionValue(name, value);
            Object previous = target.putIfAbsent(name, value);
            if (previous != null && !previous.equals(value)) {
                throw invalid("远端快照连接扩展字段重复且值不一致");
            }
        }
    }

    private void validateSafeConnectionExtension(Map<String, Object> extension) {
        for (Map.Entry<String, Object> entry : extension.entrySet()) {
            if (!SAFE_CONNECTION_EXTENSION_FIELDS.contains(entry.getKey())) {
                throw invalid("远端快照包含未知连接扩展字段");
            }
            validateSafeConnectionValue(entry.getKey(), entry.getValue());
        }
    }

    private void validateSafeConnectionValue(String name, Object value) {
        if (value == null) return;
        switch (name) {
            case "host", "serialPort", "parity", "flowControl", "byteOrder", "localBindAddress" -> {
                if (!(value instanceof String text) || text.isBlank()) throw invalid("远端快照连接文本字段不合法");
            }
            case "port", "slaveId", "baudRate", "dataBits", "interFrameDelay" -> {
                if (!(value instanceof Number number) || number.longValue() != number.doubleValue()
                        || number.longValue() < Integer.MIN_VALUE || number.longValue() > Integer.MAX_VALUE) {
                    throw invalid("远端快照连接整数字段不合法");
                }
                if ("interFrameDelay".equals(name) && number.longValue() < 0) {
                    throw invalid("远端快照帧间隔不能为负数");
                }
            }
            case "stopBits" -> {
                if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue())) {
                    throw invalid("远端快照停止位字段不合法");
                }
            }
            case "rts", "dtr", "echo" -> {
                if (!(value instanceof Boolean)) throw invalid("远端快照串口开关字段不合法");
            }
            default -> throw invalid("远端快照包含未知连接扩展字段");
        }
    }

    private void mergeLegacyAddressFields(DeviceConnection connection, Map<String, Object> extension) {
        Object host = extension.get("host");
        if (host != null) {
            if (connection.getHost() != null && !connection.getHost().equals(host)) {
                throw invalid("远端快照连接主机字段冲突");
            }
            connection.setHost((String) host);
        }
        Object port = extension.get("port");
        if (port != null) {
            int value = ((Number) port).intValue();
            if (connection.getPort() != null && connection.getPort() != value) {
                throw invalid("远端快照连接端口字段冲突");
            }
            connection.setPort(value);
        }
    }

    private Map<String, Object> objectMap(JsonNode node, String field) {
        if (node == null || node.isNull()) return new LinkedHashMap<>();
        JsonNode value = node;
        if (node.isTextual()) {
            try {
                value = new com.fasterxml.jackson.databind.ObjectMapper().readTree(node.textValue());
            } catch (Exception exception) {
                throw invalid(field + "不是合法 JSON 对象");
            }
        }
        if (!value.isObject()) throw invalid(field + "必须是 JSON 对象");
        Object result = plainValue(value);
        if (!(result instanceof Map<?, ?> map)) throw invalid(field + "必须是 JSON 对象");
        Map<String, Object> normalized = new LinkedHashMap<>();
        map.forEach((key, item) -> normalized.put(String.valueOf(key), item));
        return normalized;
    }

    private Object plainValue(JsonNode node) {
        if (node == null || node.isNull()) return null;
        if (node.isObject()) {
            Map<String, Object> result = new LinkedHashMap<>();
            node.fields().forEachRemaining(entry -> result.put(entry.getKey(), plainValue(entry.getValue())));
            return result;
        }
        if (node.isArray()) {
            List<Object> result = new ArrayList<>();
            node.forEach(item -> result.add(plainValue(item)));
            return result;
        }
        if (node.isTextual()) return node.textValue();
        if (node.isBoolean()) return node.booleanValue();
        if (node.isIntegralNumber()) return node.canConvertToInt() ? node.intValue() : node.longValue();
        if (node.isNumber()) return node.decimalValue();
        throw invalid("扩展配置值类型不合法");
    }

    private void rejectSensitive(Map<String, Object> values) {
        if (containsSensitive(values)) throw invalid("远端快照包含未受控凭据，拒绝同步");
    }

    /** 未进入扩展 Map 的顶层字段也必须拒绝，不能通过白名单丢弃凭据后继续运行。 */
    private void rejectSensitiveFields(JsonNode node) {
        if (node == null || node.isNull()) return;
        if (node.isArray()) {
            node.forEach(this::rejectSensitiveFields);
            return;
        }
        if (!node.isObject()) return;
        node.fields().forEachRemaining(entry -> {
            String name = entry.getKey().replace("_", "").replace("-", "")
                    .toLowerCase(Locale.ROOT);
            if (SENSITIVE_FIELD_NAMES.contains(name)) {
                throw invalid("远端快照包含未受控凭据，拒绝同步");
            }
            rejectSensitiveFields(entry.getValue());
        });
    }

    private boolean containsSensitive(Object value) {
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String name = String.valueOf(entry.getKey()).replace("_", "").replace("-", "")
                        .toLowerCase(Locale.ROOT);
                if (SENSITIVE_FIELD_NAMES.contains(name) || containsSensitive(entry.getValue())) return true;
            }
        } else if (value instanceof Iterable<?> iterable) {
            for (Object item : iterable) if (containsSensitive(item)) return true;
        }
        return false;
    }

    private JsonNode requiredArray(JsonNode root, String name, String label) {
        JsonNode node = root.get(name);
        if (node == null || !node.isArray()) throw invalid("远端快照缺少" + label + "全量列表");
        return node;
    }

    private String requiredText(JsonNode node, String name, String label) {
        String value = optionalText(node, name);
        if (value == null || value.isBlank()) throw invalid("远端快照缺少" + label);
        return value.trim();
    }

    private String optionalText(JsonNode node, String name) {
        JsonNode value = node.get(name);
        return value == null || value.isNull() ? null : value.isTextual() ? value.textValue() : null;
    }

    private long requiredPositiveLong(JsonNode node, String name, String label) {
        Long value = optionalLong(node, name);
        if (value == null || value < 1) throw invalid("远端快照" + label + "不合法");
        return value;
    }

    private Long optionalLong(JsonNode node, String name) {
        JsonNode value = node.get(name);
        if (value == null || value.isNull()) return null;
        if (!value.isIntegralNumber() || !value.canConvertToLong()) throw invalid("远端快照数值字段不合法");
        return value.longValue();
    }

    private Integer optionalInt(JsonNode node, String name) {
        Long value = optionalLong(node, name);
        if (value == null) return null;
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) throw invalid("远端快照整数范围不合法");
        return value.intValue();
    }

    private Double optionalDouble(JsonNode node, String name) {
        JsonNode value = node.get(name);
        if (value == null || value.isNull()) return null;
        if (!value.isNumber() || !Double.isFinite(value.doubleValue())) throw invalid("远端快照小数不合法");
        return value.doubleValue();
    }

    private IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException(message);
    }

    record DecodedSnapshot(ConfigSnapshot snapshot, String sourceVersion, long snapshotVersion) {
    }
}
