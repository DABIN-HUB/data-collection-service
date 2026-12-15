package com.wangbin.collector.storage.buffer;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.PropertyAccessor;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wangbin.collector.common.constant.CommonMapKeys;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.storage.config.TdengineProperties;
import com.wangbin.collector.storage.constant.TelemetryStorageJsonKeys;
import org.springframework.core.env.Environment;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** 在历史失败边界冻结样本，保持原有 Redis 行结构，不携带点位配置全集及可执行的采集许可。 */
final class HistoryRetryCodec {
    /** 单行编码硬上限，超限不截断原值。 */
    static final int MAX_ROW_BYTES = 256 * 1024;
    private final ObjectMapper mapper;
    private final String target;

    HistoryRetryCodec(ObjectMapper mapper, TdengineProperties td, Environment environment, String targetId) {
        this.mapper = mapper.copy().deactivateDefaultTyping()
                .setVisibility(PropertyAccessor.ALL, JsonAutoDetect.Visibility.NONE)
                .setVisibility(PropertyAccessor.FIELD, JsonAutoDetect.Visibility.ANY);
        target = td == null ? standaloneTarget(targetId) : fingerprint(td, environment, targetId);
    }

    private static String standaloneTarget(String id) {
        if (id == null || id.isBlank()) return null;
        return HexFormat.of().formatHex(HistorySpoolFiles.hash(id.getBytes(StandardCharsets.UTF_8)));
    }

    private static String fingerprint(TdengineProperties td, Environment environment, String targetId) {
        String address = environment.getProperty("spring.datasource.hikari.jdbc-url",
                environment.getProperty("spring.datasource.url", ""));
        if (address.isBlank() && (targetId == null || targetId.isBlank())) return ""; // 无法确定实际数据源，拒绝跨进程回放
        // 目标包含实际连接配置、V2 表族和显式站点版本。只保留指纹，不回显地址、凭据和标记。
        StringBuilder identity = new StringBuilder();
        for (String component : List.of(address, td.getWrite().getMode().name(),
                Objects.toString(td.getWrite().getWebsocketUrl(), ""), td.getDatabase(), td.getSuperTable(),
                td.getSubTablePrefix(), Objects.toString(targetId, ""))) {
            identity.append(component.length()).append(':').append(component);
        }
        return HexFormat.of().formatHex(HistorySpoolFiles.hash(identity.toString().getBytes(StandardCharsets.UTF_8)));
    }

    String target() { return target; }

    boolean matches(HistoryWriteRequest row) {
        return target == null ? row.getTargetDigest() == null : !target.isBlank() && target.equals(row.getTargetDigest())
                && row.getQueuedAt() > 0 && row.getRetryId() != null && !row.getRetryId().isBlank();
    }

    String freeze(HistoryWriteRequest row) {
        validate(row);
        var retry = new HistoryWriteRequest(row.getDeviceId(), row.getProtocolType(), pointSnapshot(row.getPoint()),
                row.getProcessResult(), row.getEventTs(), target, System.currentTimeMillis(), UUID.randomUUID().toString());
        var output = new LimitedOutput();
        try {
            mapper.writeValue(output, retry);
            String json = output.toString(StandardCharsets.UTF_8);
            // 确认可再次读取后才交出样本所有权，防止不可恢复的结构堵住队首。
            decode(json);
            return json;
        } catch (IOException failure) {
            throw new IllegalArgumentException("历史补写编码失败");
        }
    }

    private DataPoint pointSnapshot(DataPoint source) {
        DataPoint point = new DataPoint();
        point.setId(source.getId());
        point.setDeviceId(source.getDeviceId());
        point.setPointId(source.getPointId());
        point.setPointCode(source.getPointCode());
        point.setPointName(source.getPointName());
        point.setDeviceName(source.getDeviceName());
        point.setGroupId(source.getGroupId());
        point.setAddress(source.getAddress());
        point.setDataType(source.getDataType());
        point.setUnit(source.getUnit());
        point.setUnitId(source.getUnitId());
        point.setAlarmEnabled(source.getAlarmEnabled());
        point.setCollectionMode(source.getCollectionMode());
        point.setBaseCollectionInterval(source.getBaseCollectionInterval());
        point.setCurrentCollectionInterval(source.getCurrentCollectionInterval());
        var fields = new LinkedHashMap<String, Object>();
        fields.put(TelemetryStorageJsonKeys.REPORT_ENABLED, source.isReportEnabled());
        for (String key : List.of(CommonMapKeys.COLLECTOR_ID, CommonMapKeys.BATCH_ID, CommonMapKeys.PROCESSING_VERSION)) {
            Object value = source.getAdditionalConfig(key);
            if (value != null) fields.put(key, value);
        }
        point.setAdditionalConfig(fields);
        return point;
    }

    HistoryWriteRequest decode(String json) throws IOException {
        if (oversized(json)) throw new IOException("历史补写负载超限");
        HistoryWriteRequest row = mapper.readerFor(HistoryWriteRequest.class)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(json);
        validate(row);
        return row;
    }

    /** 业务类型不兼容时仅复核外层目标；超限负载不能安全判断归属，原地保留。 */
    boolean foreignOrOversized(String json) {
        if (oversized(json)) return true;
        try {
            Binding binding = mapper.readerFor(Binding.class).without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .readValue(json);
            return binding != null && !Objects.equals(target, binding.targetDigest());
        } catch (IOException | RuntimeException malformed) {
            return false;
        }
    }

    private record Binding(String targetDigest) { }

    private boolean oversized(String json) {
        return json == null || json.length() > MAX_ROW_BYTES || json.getBytes(StandardCharsets.UTF_8).length > MAX_ROW_BYTES;
    }

    private void validate(HistoryWriteRequest row) {
        if (row == null || row.getDeviceId() == null || row.getDeviceId().isBlank() || row.getPoint() == null
                || row.getPoint().getPointId() == null || row.getPoint().getPointId().isBlank()
                || row.getPoint().getPointId().trim().getBytes(StandardCharsets.UTF_8).length > 128
                || row.getProcessResult() == null || row.getEventTs() <= 0
                || (row.getPoint().getDeviceId() != null && !row.getDeviceId().equals(row.getPoint().getDeviceId()))) {
            throw new IllegalArgumentException("历史补写身份或时间无效");
        }
    }

    private static final class LimitedOutput extends ByteArrayOutputStream {
        @Override
        public void write(byte[] data, int off, int length) {
            if (length > MAX_ROW_BYTES - count) throw new IllegalArgumentException("历史补写负载超限");
            super.write(data, off, length);
        }

        @Override
        public void write(int value) {
            if (count >= MAX_ROW_BYTES) throw new IllegalArgumentException("历史补写负载超限");
            super.write(value);
        }
    }
}
