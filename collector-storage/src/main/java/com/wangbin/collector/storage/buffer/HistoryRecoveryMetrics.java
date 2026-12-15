package com.wangbin.collector.storage.buffer;

import com.wangbin.collector.storage.buffer.HistoryRecoverySnapshot.Evidence;
import com.wangbin.collector.storage.buffer.HistoryRecoverySnapshot.Scope;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;

/** 按原因聚合行次和有界设备点位范围；速率按单调时间滚动，不依赖打开诊断页面。 */
final class HistoryRecoveryMetrics {
    enum Reason {
        QUEUE_FULL("DROPPED"), ENCODING("DROPPED"), DISABLED("DROPPED"), CLOSED("DROPPED"),
        REJECTED("PRESSURE"), WRITE_FAILED("PRESSURE"), REDIS_FULL("PRESSURE"), DISK_FULL("PRESSURE"),
        REDIS_UNAVAILABLE("UNKNOWN"), REDIS_ADMISSION("UNKNOWN"), ISOLATED("UNKNOWN"), TARGET("UNKNOWN"),
        CHECKPOINT("UNKNOWN"), CORRUPT("UNKNOWN"), UNCONFIRMED("UNKNOWN"), REDIS_ACK("UNKNOWN"), SHUTDOWN("UNKNOWN"),
        MEMORY_REPLAY("RECOVERED"), REDIS_REPLAY("RECOVERED"), DISK_REPLAY("RECOVERED");

        final String kind;
        Reason(String kind) { this.kind = kind; }
    }

    private final EnumMap<Reason, Range> events = new EnumMap<>(Reason.class);
    final Flow memory = new Flow();
    final Flow redis = new Flow();
    final Flow disk = new Flow();
    final Flow bytes = new Flow();

    void event(Reason reason, long timestamp) {
        event(reason, timestamp, null, null);
    }

    synchronized void event(Reason reason, long timestamp, String deviceId, String pointId) {
        events.computeIfAbsent(reason, ignored -> new Range()).add(timestamp, deviceId, pointId);
    }

    void row(Reason reason, HistoryWriteRequest row) {
        if (row == null) event(reason, 0);
        else event(reason, row.getEventTs(), row.getDeviceId(), pointId(row));
    }

    static String pointId(HistoryWriteRequest row) {
        var point = row.getPoint();
        if (point == null || row.getDeviceId() == null || (point.getDeviceId() != null
                && !row.getDeviceId().equals(point.getDeviceId()))) return null;
        return point.getPointId();
    }

    void rows(Reason reason, List<HistoryWriteRequest> rows) {
        for (var request : rows) if (request != null) row(reason, request);
    }

    /** 按固定原因合并严格档历史证据，不把上次进程计数计入本次速率。 */
    synchronized void restore(List<Evidence> previous) {
        var restored = new EnumMap<Reason, Range>(Reason.class);
        for (var item : previous) {
            Reason reason = Reason.valueOf(item.reason());
            if (!reason.kind.equals(item.kind()) || item.rows() <= 0 || item.lastSeen() <= 0
                    || restored.containsKey(reason) || events.containsKey(reason)
                    || (item.firstEvent() == null) != (item.lastEvent() == null)
                    || item.firstEvent() != null && (item.firstEvent() <= 0 || item.lastEvent() < item.firstEvent())) {
                throw new IllegalArgumentException("检查点统计无效");
            }
            restored.put(reason, new Range(item));
        }
        events.putAll(restored);
    }

    synchronized List<Evidence> snapshot() {
        List<Evidence> result = new ArrayList<>();
        events.forEach((reason, range) -> result.add(range.snapshot(reason)));
        return List.copyOf(result);
    }

    /** 仅磁盘单消费者提交该原因。先生成候选，不持有采集计数锁等待文件写入。 */
    synchronized Range prepareDiskReplay(List<HistoryWriteRequest> rows) {
        Range current = events.get(Reason.DISK_REPLAY);
        Range next = current == null ? new Range() : new Range(current.snapshot(Reason.DISK_REPLAY));
        for (var request : rows) next.add(request.getEventTs(), request.getDeviceId(), pointId(request));
        return next;
    }

    synchronized void publishDiskReplay(Range confirmed) {
        events.put(Reason.DISK_REPLAY, confirmed);
    }

    static final class Range {
        /** 每种原因最多占用 480 字节范围明细，为原 16 KiB 检查点的游标和全量汇总留足额度。 */
        private static final int SCOPE_BUDGET = 480;
        private final List<Scope> scopes = new ArrayList<>();
        private int remaining = SCOPE_BUDGET;
        private long unscoped;
        long count;
        Long first;
        Long last;
        long seen;

        Range() { }

        Range(Evidence item) {
            count = item.rows();
            first = item.firstEvent();
            last = item.lastEvent();
            seen = item.lastSeen();
            unscoped = item.unscopedRows();
            long total = unscoped;
            for (Scope scope : item.scopes()) {
                if (scope.rows() <= 0 || first == null || scope.firstEvent() < first || scope.lastEvent() > last
                        || scope.firstEvent() > scope.lastEvent() || index(scope.deviceId(), scope.pointId()) >= 0
                        || !reserve(scope.deviceId(), scope.pointId())) {
                    throw new IllegalArgumentException("历史证据范围无效");
                }
                total = Math.addExact(total, scope.rows());
                scopes.add(scope);
            }
            if (unscoped < 0 || total != count) throw new IllegalArgumentException("历史证据行数不符");
        }

        Evidence snapshot(Reason reason) {
            return new Evidence(reason.kind, reason.name(), count, first, last, seen, scopes, unscoped);
        }

        void add(long ts, String deviceId, String pointId) {
            count++;
            seen = System.currentTimeMillis();
            if (ts <= 0) {
                unscoped++;
                return;
            }
            if (first == null || ts < first) first = ts;
            if (last == null || ts > last) last = ts;
            int i = index(deviceId, pointId);
            if (i >= 0) {
                Scope old = scopes.get(i);
                scopes.set(i, new Scope(deviceId, pointId, old.rows() + 1,
                        Math.min(ts, old.firstEvent()), Math.max(ts, old.lastEvent())));
            } else if (reserve(deviceId, pointId)) {
                scopes.add(new Scope(deviceId, pointId, 1, ts, ts));
            } else {
                unscoped++;
            }
        }

        private int index(String deviceId, String pointId) {
            for (int i = 0; i < scopes.size(); i++) {
                Scope scope = scopes.get(i);
                if (scope.deviceId().equals(deviceId) && scope.pointId().equals(pointId)) return i;
            }
            return -1;
        }

        private boolean reserve(String deviceId, String pointId) {
            // 固定字段、标点和三个长整数按最大编码长度预留；不截断或拼接身份。
            if (remaining < 136) return false;
            int cost = 136 + idBytes(deviceId) + idBytes(pointId);
            if (cost > remaining) return false;
            remaining -= cost;
            return true;
        }

        private int idBytes(String id) {
            if (id == null || id.length() > 128 || id.isBlank()) return SCOPE_BUDGET;
            int bytes = id.getBytes(StandardCharsets.UTF_8).length;
            for (int i = 0; i < id.length(); i++) {
                char ch = id.charAt(i);
                if (Character.isISOControl(ch) || Character.isSurrogate(ch)) return SCOPE_BUDGET;
                if (ch == '"' || ch == '\\') bytes++;
            }
            return bytes;
        }
    }

    static final class Flow {
        /** 每秒一个桶，当前秒和之前 59 秒，不把早期突发流量永久计入预测。 */
        private final long[][] buckets = new long[60][4];
        private final long start = System.nanoTime();

        synchronized void record(long in, long out, long confirmed) {
            long second = (System.nanoTime() - start) / 1_000_000_000L;
            long[] bucket = buckets[(int) (second % buckets.length)];
            if (bucket[0] != second) {
                bucket[0] = second;
                bucket[1] = bucket[2] = bucket[3] = 0L;
            }
            bucket[1] += in;
            bucket[2] += out;
            bucket[3] += confirmed;
        }

        synchronized HistoryRecoverySnapshot.Queue sample(Long count, long limit, Long oldest, Long first, Long last) {
            long in = 0, out = 0, confirmed = 0;
            double elapsed = (System.nanoTime() - start) / 1_000_000_000D;
            for (long[] bucket : buckets) {
                if (bucket[0] <= (long) elapsed - buckets.length) continue;
                in += bucket[1];
                out += bucket[2];
                confirmed += bucket[3];
            }
            double seconds = Math.max(1D, Math.min(buckets.length, elapsed));
            Long eta = null;
            if (count != null && limit > 0) {
                if (count >= limit) eta = 0L;
                else if (in > out) eta = (long) Math.ceil((limit - count) * seconds / (in - out));
            }
            return new HistoryRecoverySnapshot.Queue(count, limit, oldest, first, last,
                    in / seconds, out / seconds, confirmed / seconds, eta);
        }
    }
}
