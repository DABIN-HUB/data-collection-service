package com.wangbin.collector.core.config.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import com.wangbin.collector.common.constant.CommonMapKeys;
import com.wangbin.collector.core.config.protocol.LegacyProtocolAlias;

import java.util.List;

/** 配置差异和启动证据共用的物理字段范围；不包含点位展示名、写入模板或连接凭据。 */
public final class PointPhysicalFields {
    /** 既有摘要的固定输入顺序，每一项依次读取顶层和扩展字段，不允许重排。 */
    public static final List<String> BASE = List.of(CommonMapKeys.ADDRESS, "dataType", "unit", "scalingFactor", "offset",
            "unitId", "commonAddress", "precision", "driverDataType", "byteOrder", "wordOrder", "dptId",
            "bitIndex", "bitOffset", "registerType", "functionCode", "slaveId", "encoding", "transform", "expression");
    /** MQTT 采集使用的扩展参数，保留原始主题空格与 JSON 路径大小写。 */
    public static final List<String> MQTT_INPUTS = List.of(CommonMapKeys.TOPIC, "jsonPath", "payloadEncoding", "charset");

    private PointPhysicalFields() { }

    /** 接受已解析的扩展对象，兼容旧协议别名；没有读取扩展的点继续沿用原摘要。 */
    public static boolean usesMqttInputs(String protocol, JsonNode point, JsonNode extra) {
        var mqtt = LegacyProtocolAlias.MQTT_SSL;
        if (protocol == null || !(mqtt.primaryCode().equalsIgnoreCase(protocol.trim())
                || mqtt.alias().equalsIgnoreCase(protocol.trim()))) return false;
        return MQTT_INPUTS.stream().anyMatch(extra::hasNonNull) || usesPointCode(point, extra);
    }

    /** 主题为空时驱动使用地址；两种合法模板写法均含同一个花括号占位符。 */
    public static boolean usesPointCode(JsonNode point, JsonNode extra) {
        String topic = extra.path(CommonMapKeys.TOPIC).asText("");
        if (topic.isBlank()) topic = point.path(CommonMapKeys.ADDRESS).asText("");
        return topic.contains("{" + CommonMapKeys.POINT_CODE + "}");
    }
}
