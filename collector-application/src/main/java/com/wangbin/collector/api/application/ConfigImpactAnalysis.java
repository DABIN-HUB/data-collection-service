package com.wangbin.collector.api.application;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.wangbin.collector.api.controller.dto.ConfigChange.*;
import com.wangbin.collector.common.constant.CommonMapKeys;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.core.config.persistence.DeviceConfiguration;
import com.wangbin.collector.core.config.persistence.PointPhysicalFields;
import com.wangbin.collector.core.config.security.SensitiveConfigSanitizer;

import java.util.*;

/** 只比较持久化白名单。点位由稳定身份匹配，排序另计；绝不把原件或自由文本放进差异。 */
final class ConfigImpactAnalysis {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private static final TypeReference<Map<String, Object>> POINT_OPTIONS = new TypeReference<>() { };
    private static final int MAX_FIELDS = 200;
    private static final int MAX_DEPTH = 32;
    private static final List<String> CONTAINERS = List.of("authConfig", "authParams", "extJson", "additionalConfig", "alarmRule");
    private static final Set<String> CONNECTION = Set.of("protocolType", "connectionType", "ipAddress", "port", "authConfig");
    private static final Set<String> CYCLE = Set.of("collectionInterval", "reportInterval", "baseCollectionInterval",
            "minCollectionInterval", "maxCollectionInterval", "collectionMode", "subscriptionInterval");
    private static final Set<String> PHYSICAL = Set.copyOf(PointPhysicalFields.BASE);
    private static final Set<String> DISPLAY = Set.of("pointName", "pointCode", "pointAlias", "deviceName", "deviceAlias",
            "unit", "dataType", "protocolType", "collectionMode", "readWrite");

    record Document(ObjectNode device, ObjectNode connection, Map<String, ObjectNode> points) {
        @Override public String toString() { return "Document[已隐藏配置]"; }
    }

    private final List<Field> fields = new ArrayList<>();
    private boolean truncated;
    private boolean cycle;

    static Document document(DeviceConfiguration source) {
        Map<String, ObjectNode> points = new LinkedHashMap<>();
        if (source == null) return new Document(JSON.createObjectNode(), JSON.createObjectNode(), points);
        ObjectNode device = entity(source.deviceJson());
        device.remove("id");
        for (var point : source.points()) points.put(point.pointId(), entity(point.configJson()));
        return new Document(device, entity(source.connection() == null ? null : source.connection().configJson()), points);
    }

    static ObjectNode entity(String json) {
        if (json == null) return JSON.createObjectNode();
        try {
            if (!(JSON.readTree(json) instanceof ObjectNode row)) throw new IllegalArgumentException();
            row.remove(List.of("createTime", "updateTime"));
            for (String name : CONTAINERS) {
                JsonNode nested = row.get(name);
                if (nested != null && nested.isTextual() && !nested.textValue().isBlank()) {
                    row.set(name, JSON.readTree(nested.textValue()));
                }
            }
            return row;
        } catch (JsonProcessingException failure) {
            throw new IllegalArgumentException("配置扩展结构无效");
        }
    }

    Impact compare(Document before, Document after, List<String> conflicts, boolean replaceAll) {
        boolean masked = hasMask(after);
        boolean protocol = !same(before.device().get("protocolType"), after.device().get("protocolType"));
        boolean rebuild = !same(before.connection(), after.connection())
                || CONNECTION.stream().anyMatch(key -> !same(before.device().get(key), after.device().get(key)));
        boolean cloud = !same(before.device().get("cloudTarget"), after.device().get("cloudTarget"));
        String fromProtocol = before.device().path("protocolType").textValue();
        String toProtocol = after.device().path("protocolType").textValue();
        walk(null, "device", before.device(), after.device(), List.of(), false, 0);
        walk(null, "connection", before.connection(), after.connection(), List.of(), false, 0);
        // 全设备周期改变也会影响未编辑的点；不要让前一个点的周期变化扩散到同表其他点。
        boolean deviceCycle = cycle;
        int added = 0, removed = 0, modified = 0, physical = 0, alarms = 0, reports = 0;
        var ids = new LinkedHashSet<>(before.points().keySet());
        ids.addAll(after.points().keySet());
        for (String id : ids) {
            ObjectNode left = before.points().get(id), right = after.points().get(id);
            boolean different = !same(left, right);
            if (different || cloud || rebuild || deviceCycle) {
                if (alarm(left) || alarm(right)) alarms++;
                if (report(left) || report(right)) reports++;
            }
            if (left == null || right == null) {
                if (left == null) added++; else removed++;
                add(id, "point", left, right, false);
                continue;
            }
            var changes = different ? physicalFields(left, right, fromProtocol, toProtocol) : List.<String>of();
            if (protocol || !changes.isEmpty()) physical++;
            if (different) {
                modified++;
                walk(id, "point", left, right, changes, false, 0);
            }
        }
        boolean reordered = !before.points().keySet().stream().filter(after.points()::containsKey).toList()
                .equals(after.points().keySet().stream().filter(before.points()::containsKey).toList());
        boolean replace = replaceAll || removed > 0 && removed == before.points().size();
        boolean changed = !fields.isEmpty() || reordered;
        Interruption interruption = !changed ? Interruption.UNCHANGED : rebuild || cycle || removed > 0 || physical > 0
                ? Interruption.POSSIBLE : Interruption.UNKNOWN;
        return new Impact(added, removed, modified, physical, alarms, reports, rebuild, cycle, cloud, replace,
                reordered, interruption, List.copyOf(conflicts), List.copyOf(fields), truncated, masked);
    }

    static List<String> physicalFields(ObjectNode left, ObjectNode right, String fromProtocol, String toProtocol) {
        List<String> result = new ArrayList<>();
        var current = left.path("additionalConfig");
        var candidate = right.path("additionalConfig");
        for (String name : PHYSICAL) {
            if (!same(left.get(name), right.get(name))) result.add(name);
            if (!same(current.get(name), candidate.get(name))) result.add("additionalConfig." + name);
        }
        if (PointPhysicalFields.usesMqttInputs(fromProtocol, left, current)
                || PointPhysicalFields.usesMqttInputs(toProtocol, right, candidate)) {
            for (String name : PointPhysicalFields.MQTT_INPUTS) {
                if (!same(current.get(name), candidate.get(name))) result.add("additionalConfig." + name);
            }
            if ((PointPhysicalFields.usesPointCode(left, current) || PointPhysicalFields.usesPointCode(right, candidate))
                    && !same(left.get(CommonMapKeys.POINT_CODE), right.get(CommonMapKeys.POINT_CODE))) {
                result.add(CommonMapKeys.POINT_CODE);
            }
        }
        result.sort(String::compareTo);
        return result;
    }

    private static boolean alarm(ObjectNode point) {
        return point != null && (point.path("alarmEnabled").asBoolean() || point.hasNonNull("alarmRule"));
    }

    private static boolean report(ObjectNode point) {
        if (point == null) return false;
        JsonNode config = point.path("additionalConfig");
        // 与影子入口一致：没有属性映射时，事件仍可能按点位编码或身份上报。
        DataPoint policy = new DataPoint();
        if (config.isObject()) {
            policy.setAdditionalConfig(JSON.convertValue(config, POINT_OPTIONS));
        }
        return policy.isEventReportingEnabled() || policy.isReportEnabled() || policy.getReportField() != null;
    }

    private static boolean same(JsonNode left, JsonNode right) {
        if (left == null || right == null) return left == right;
        return left.equals((a, b) -> a.isNumber() && b.isNumber() ? a.decimalValue().compareTo(b.decimalValue())
                : a.equals(b) ? 0 : 1, right);
    }

    static boolean hasMask(Document document) {
        return containsMask(document.device(), 0) || containsMask(document.connection(), 0)
                || document.points().values().stream().anyMatch(point -> containsMask(point, 0));
    }

    private static boolean containsMask(JsonNode node, int depth) {
        if (node == null) return false;
        if (depth > MAX_DEPTH) throw new IllegalArgumentException("配置扩展层级过深");
        if (node.isTextual()) return SensitiveConfigSanitizer.MASKED_VALUE.equals(node.textValue());
        for (JsonNode child : node) if (containsMask(child, depth + 1)) return true;
        return false;
    }

    private void walk(String id, String path, JsonNode left, JsonNode right,
                      List<String> changes, boolean physical, int depth) {
        if (same(left, right)) return;
        if (depth > MAX_DEPTH) throw new IllegalArgumentException("配置扩展层级过深");
        if (left != null && right != null && left.isObject() && right.isObject()) {
            Set<String> keys = new TreeSet<>();
            left.fieldNames().forEachRemaining(keys::add);
            right.fieldNames().forEachRemaining(keys::add);
            for (String key : keys) {
                if (same(left.get(key), right.get(key))) continue;
                cycle |= CYCLE.contains(key);
                String label = key.matches("[a-zA-Z_][a-zA-Z0-9_-]{0,47}") ? key : "扩展字段";
                String child = path + "." + label;
                boolean semantic = physical || child.equals("device.protocolType")
                        || id != null && changes.contains(child.substring("point.".length()));
                walk(id, child, left.get(key), right.get(key), changes, semantic, depth + 1);
            }
        } else if (left != null && right != null && left.isArray() && right.isArray()) {
            for (int i = 0; i < Math.max(left.size(), right.size()); i++) {
                walk(id, path + "[" + i + "]", left.get(i), right.get(i), changes, physical, depth + 1);
            }
        } else {
            add(id, path, left, right, physical || path.equals("point.additionalConfig")
                    && changes.stream().anyMatch(field -> field.startsWith("additionalConfig.")));
        }
    }

    private void add(String id, String path, JsonNode left, JsonNode right, boolean physical) {
        if (fields.size() >= MAX_FIELDS) {
            truncated = true;
            return;
        }
        Operation operation = left == null || left.isNull() ? Operation.ADD
                : right == null || right.isNull() ? Operation.REMOVE : Operation.MODIFY;
        fields.add(new Field(id, path, operation, display(path, left), display(path, right), physical));
    }

    private String display(String path, JsonNode node) {
        if (node == null || node.isNull()) return null;
        int dot = path.indexOf('.');
        if (dot < 0 || dot != path.lastIndexOf('.')) return null;
        String key = path.substring(dot + 1);
        if (node.isNumber() && (PHYSICAL.contains(key) || CYCLE.contains(key))) return node.asText();
        if (!DISPLAY.contains(key) || !node.isTextual() || node.textValue().length() > 100) return null;
        return node.textValue();
    }
}
