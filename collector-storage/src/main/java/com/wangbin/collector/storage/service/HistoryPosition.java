package com.wangbin.collector.storage.service;

import com.wangbin.collector.common.constant.CommonMapKeys;
import com.wangbin.collector.storage.constant.TelemetryStorageJsonKeys;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Map;

/**
 * 一个设备、一个点位内的稳定行序。事件毫秒和存储时刻降序，复合键按原始字节升序。
 * 旧表没有复合键，使用旧写入器的点位键，只有三个分量全部相同才优先保留新表记录。
 */
record HistoryPosition(long event, long tick, String key) implements Comparable<HistoryPosition> {
    private static final int KEY_BYTES = 128;
    private static final int TICK_WIDTH = 19;
    private static final HexFormat HEX = HexFormat.of();

    HistoryPosition {
        if (event <= 0 || tick <= 0 || key == null || key.isBlank() || key.indexOf(0) >= 0
                || key.getBytes(StandardCharsets.UTF_8).length > KEY_BYTES) {
            throw new IllegalArgumentException("历史行位置无效");
        }
    }

    /** 用文本传递存储精度，避免浏览器把长整数舍入到相邻记录。 */
    String token() {
        String digits = Long.toString(tick);
        return "0".repeat(TICK_WIDTH - digits.length()) + digits + "." + hexKey();
    }

    static HistoryPosition parse(Long event, String token) {
        if (token == null) return null;
        int keyOffset = TICK_WIDTH + 1;
        if (event == null || token.length() <= keyOffset || token.length() > keyOffset + KEY_BYTES * 2
                || token.charAt(TICK_WIDTH) != '.') throw new IllegalArgumentException("历史续读位置缺失或过长");
        var position = new HistoryPosition(event, Long.parseLong(token.substring(0, TICK_WIDTH)),
                new String(HEX.parseHex(token.substring(keyOffset)), StandardCharsets.UTF_8));
        if (!position.token().equals(token)) throw new IllegalArgumentException("历史续读位置格式不符");
        return position;
    }

    static HistoryPosition from(Map<String, Object> row, boolean v2) {
        String point = text(row, "point_id", CommonMapKeys.POINT_ID);
        String key = v2 ? text(row, "point_key", "pointKey") : point.trim();
        return new HistoryPosition(positive(row, "event_ts", "eventTs"), positive(row, "storage_tick", "storageTick"), key);
    }

    static String text(Map<String, Object> row, String column, String property) {
        Object value = row.getOrDefault(column, row.get(property));
        if (value instanceof byte[] bytes) return new String(bytes, StandardCharsets.UTF_8);
        return value == null ? "" : value.toString();
    }

    private static long positive(Map<String, Object> row, String column, String property) {
        try {
            return Long.parseLong(text(row, column, property));
        } catch (NumberFormatException invalid) {
            throw new IllegalStateException("历史时间键不可核实");
        }
    }

    boolean includesOldPointKey(String pointId) {
        return HEX.formatHex(pointId.trim().getBytes(StandardCharsets.UTF_8)).compareTo(hexKey()) > 0;
    }

    private String hexKey() {
        return HEX.formatHex(key.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public int compareTo(HistoryPosition other) {
        int time = Long.compare(other.event, event);
        if (time != 0) return time;
        int stored = Long.compare(other.tick, tick);
        return stored != 0 ? stored : hexKey().compareTo(other.hexKey());
    }

    /** 裁掉内部排序列，保留原始事件、设备标签和业务数据，禁止向响应投影可变数据库行。 */
    Map<String, Object> project(Map<String, Object> row, boolean withPosition) {
        var copy = new java.util.LinkedHashMap<>(row);
        copy.remove("point_key");
        copy.remove("pointKey");
        copy.remove("storage_tick");
        copy.remove("storageTick");
        if (withPosition) copy.put(TelemetryStorageJsonKeys.HISTORY_POSITION, token());
        return java.util.Collections.unmodifiableMap(copy);
    }
}
