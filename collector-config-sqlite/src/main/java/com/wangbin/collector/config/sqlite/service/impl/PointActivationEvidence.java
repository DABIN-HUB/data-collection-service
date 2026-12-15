package com.wangbin.collector.config.sqlite.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.wangbin.collector.common.constant.CommonMapKeys;
import com.wangbin.collector.config.sqlite.codec.ConfigurationJsonCodec;
import com.wangbin.collector.core.config.persistence.DeviceVersionHistory.PointVersion;
import com.wangbin.collector.core.config.persistence.DeviceVersionHistory.Source;
import com.wangbin.collector.core.config.persistence.PointPhysicalFields;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/** 仅从该修订的本地原件提取物理证据。点名不参与指纹，哈希及原件均不出配置服务。 */
final class PointActivationEvidence {
    /** 内部移除标记，与任何在用点的指纹不相交。 */
    static final String ABSENT = "absent-v1";
    /** 限制单次交给 SQLite 的点位数，不逐点往返。 */
    private static final int CHUNK_SIZE = 256;
    /** 标记覆盖了 MQTT 读取扩展的证据，旧指纹不证明这些扩展未改变。 */
    private static final String MQTT_FORMAT = "mqtt-v2:";
    private final ConfigurationJsonCodec codec;

    PointActivationEvidence(ConfigurationJsonCodec codec) {
        this.codec = codec;
    }

    record Chunk(String json, int size) { }

    List<Chunk> prepare(Source source, String snapshot) {
        var config = codec.decodeLocalDevice(snapshot);
        var device = codec.readJson(config.deviceJson());
        if (!source.deviceId().equals(config.deviceId()) || !source.protocol().equals(device.path("protocolType").textValue())) {
            throw new IllegalStateException("运行设备与版本原件不一致");
        }
        List<Chunk> chunks = new ArrayList<>();
        var rows = JsonNodeFactory.instance.arrayNode();
        for (var point : config.points()) {
            var node = codec.readJson(point.configJson());
            rows.addObject().put("pointId", point.pointId()).put("hash", fingerprint(source.protocol(), node))
                    .put("unit", node.path("unit").textValue());
            if (rows.size() == CHUNK_SIZE) {
                chunks.add(new Chunk(rows.toString(), rows.size()));
                rows.removeAll();
            }
        }
        if (!rows.isEmpty()) chunks.add(new Chunk(rows.toString(), rows.size()));
        return chunks;
    }

    /** 一条修订只能有一个首次生效时刻。重复、倒序、残缺或原件不符时不返回可认领的区间。 */
    List<PointVersion> checked(List<PointVersion> rows, String incarnation, long baseRevision) {
        long revision = 0;
        long started = 0;
        int trustedStart = 0;
        for (int index = 0; index < rows.size(); index++) {
            var row = rows.get(index);
            if (!incarnation.equals(row.incarnation()) || row.revision() <= revision || row.savedAt() <= 0
                    || row.savedAt() < started || "DELETE".equals(row.operation())) return List.of();
            revision = row.revision();
            if (row.effectiveAt() == null) {
                if (row.semanticHash() != null || row.recordedUnit() != null) return List.of();
                continue;
            }
            if (row.effectiveAt() < row.savedAt() || row.effectiveAt() <= started) return List.of();
            started = row.effectiveAt();
            var point = row.pointJson() == null ? null : codec.readJson(row.pointJson());
            String hash = point == null ? ABSENT : fingerprint(row.protocol(), point);
            if (!Objects.equals(point == null ? null : point.path("unit").textValue(), row.recordedUnit())) return List.of();
            if (!hash.equals(row.semanticHash())) {
                // 只识别能用旧算法复核的历史行；它和更早的记录不参与新分段，不回写旧库。
                if (!hash.startsWith(MQTT_FORMAT) || !fingerprint(row.protocol(), point, false).equals(row.semanticHash())) {
                    return List.of();
                }
                trustedStart = index + 1;
            }
        }
        return revision == baseRevision && rows.size() <= 50
                ? List.copyOf(rows.subList(trustedStart, rows.size())) : List.of();
    }

    private String fingerprint(String protocol, JsonNode point) {
        return fingerprint(protocol, point, true);
    }

    private String fingerprint(String protocol, JsonNode point, boolean includeMqtt) {
        if (protocol == null || protocol.isBlank() || !point.isObject()) throw new IllegalStateException("缺少点位物理证据");
        var values = JsonNodeFactory.instance.arrayNode().add(protocol);
        JsonNode extra = point.path("additionalConfig");
        if (extra.isTextual() && !extra.textValue().isBlank()) extra = codec.readJson(extra.textValue());
        for (String field : PointPhysicalFields.BASE) {
            values.add(point.get(field));
            values.add(extra.get(field));
        }
        boolean mqtt = includeMqtt && PointPhysicalFields.usesMqttInputs(protocol, point, extra);
        if (mqtt) {
            for (String field : PointPhysicalFields.MQTT_INPUTS) values.add(extra.get(field));
            if (PointPhysicalFields.usesPointCode(point, extra)) values.add(point.get(CommonMapKeys.POINT_CODE));
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(values.toString().getBytes(StandardCharsets.UTF_8));
            return (mqtt ? MQTT_FORMAT : "") + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("物理证据摘要不可用", unavailable);
        }
    }
}
