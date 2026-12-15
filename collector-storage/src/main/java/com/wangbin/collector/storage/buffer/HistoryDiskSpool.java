package com.wangbin.collector.storage.buffer;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static com.wangbin.collector.storage.buffer.HistoryRecoveryMetrics.Reason;
import static com.wangbin.collector.storage.buffer.HistorySpoolFiles.HASH_BYTES;
import static com.wangbin.collector.storage.buffer.HistorySpoolFiles.require;

/**
 * 单所有者、只追加的不可变段。先发布段，再推进尾号；先发布确认检查点，再回收整段。
 * 崩溃时最多一个已发布的尾段尚未登记，或一个已确认的头段尚未删除。其他缺口一律保留现场。
 * 仅在存储线程读写；返回给历史写入器的批次不持有目录监视器。
 */
@Slf4j
final class HistoryDiskSpool {
    /** 固定版本的检查点文件名。 */
    private static final String STATE = "checkpoint-v1";
    /** 只认无前导零的正序号，不接受路径参数。 */
    private static final Pattern SEGMENT = Pattern.compile("[1-9][0-9]{0,18}\\.seg");
    /** 同时限制文件数和每段解析内存。 */
    private static final int MAX_SEGMENTS = 8192;
    /** 单段含摘要的字节上限。 */
    private static final int MAX_FRAME = 1024 * 1024;
    /** 同时为旧检查点和临时检查点保留额度。 */
    private static final int MAX_STATE = 16 * 1024;
    /** 严格档每次确认不超过此行数。 */
    private static final int STRICT_STEP = 32;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HistoryRetryCodec codec;
    private final HistoryRecoveryMetrics metrics;
    private final long quota;
    private final long reserve;
    private final boolean strict;
    private HistorySpoolFiles files;
    private Cursor cursor;
    private List<HistoryRecoverySnapshot.Evidence> retained = List.of();
    private long segmentBytes;
    private long stateBytes;
    private Long oldest;
    private Long first;
    private Long last;
    private volatile HistoryRecoverySnapshot.Disk snapshot;
    private Status status = Status.DISABLED;
    private boolean closed;

    private enum Status { DISABLED, READY, FULL, BLOCKED, TARGET_MISMATCH, CORRUPT }

    private record Segment(long sequence, String target, List<String> rows) { }
    record Claim(long sequence, int offset, int total, List<HistoryWriteRequest> rows) { }

    /** 只允许固定结构，按实际确认行数核对，不用采样间隔推断缺失条数。 */
    private record Journal(Cursor cursor, List<HistoryRecoverySnapshot.Evidence> evidence) { }

    private record Cursor(String target, long head, long tail, int offset, long admitted, long confirmed,
                          long dirtySince, Long unknownSince, Long unknownUntil) { }

    HistoryDiskSpool(HistoryBufferProperties properties, HistoryRetryCodec codec, HistoryRecoveryMetrics metrics) {
        this.codec = codec;
        this.metrics = metrics;
        quota = properties.getDiskMaxBytes();
        reserve = properties.getDiskReserveBytes();
        strict = properties.getTier() == HistoryBufferProperties.Tier.STRICT;
        if (properties.isEnabled() && properties.isDiskEnabled()
                && properties.getTier() != HistoryBufferProperties.Tier.NORMAL) {
            try {
                require(quota >= MAX_FRAME && quota <= 16L * 1024 * MAX_FRAME && reserve >= 0);
                require(codec.target() != null && !codec.target().isBlank());
                files = new HistorySpoolFiles(properties.getDiskDirectory());
                restore();
            } catch (IOException | RuntimeException failure) {
                block(files == null ? Status.BLOCKED : Status.CORRUPT);
                release();
            }
        }
        update();
    }

    private void restore() throws IOException {
        long now = System.currentTimeMillis();
        if (files.fresh) {
            require(available() >= MAX_STATE);
            commit(new Cursor(codec.target(), 1, 0, 0, 0, 0, now, null, null));
            status = Status.READY;
            return;
        }
        Journal journal = mapper.readValue(files.read(STATE, MAX_STATE), Journal.class);
        Cursor previous = journal.cursor();
        if (!codec.target().equals(previous.target())) {
            block(Status.TARGET_MISMATCH);
            release();
            return;
        }
        require(previous.head() > 0 && previous.tail() >= previous.head() - 1 && previous.tail() < Long.MAX_VALUE
                && previous.offset() >= 0 && previous.confirmed() >= previous.offset()
                && previous.admitted() >= previous.confirmed() && previous.dirtySince() >= 0
                && (previous.unknownSince() == null) == (previous.unknownUntil() == null));
        retained = List.copyOf(journal.evidence());
        for (var event : retained) {
            if (Reason.DISK_REPLAY.name().equals(event.reason())) require(event.rows() <= previous.confirmed());
        }
        metrics.restore(retained);
        var found = new TreeSet<Long>();
        boolean temp = false;
        String unpublished = null;
        try (var entries = Files.newDirectoryStream(files.directory())) {
            for (var entry : entries) {
                String name = entry.getFileName().toString();
                if (name.equals(STATE) || name.equals(HistorySpoolFiles.LOCK)) continue;
                if (name.equals(STATE + ".tmp")) {
                    require(files.size(name) <= MAX_STATE);
                    temp = true;
                    continue;
                }
                if (name.equals((previous.tail() + 1) + ".seg.tmp")) {
                    unpublished = name;
                    continue;
                }
                require(SEGMENT.matcher(name).matches() && found.size() <= MAX_SEGMENTS);
                long id = Long.parseLong(name.substring(0, name.indexOf('.')));
                require(found.add(id));
                long size = files.size(name);
                require(size <= MAX_FRAME);
                segmentBytes += size;
            }
        }
        // 仅恢复已完整落盘、摘要和目标均正确的唯一下一段；残缺帧不覆盖、不删除。
        if (unpublished != null) {
            long id = previous.tail() + 1;
            Segment tail = mapper.readValue(files.read(unpublished, MAX_FRAME), Segment.class);
            require(tail.sequence() == id && codec.target().equals(tail.target()) && found.add(id));
            segmentBytes += files.size(unpublished);
            require(segmentBytes <= quota - 2L * MAX_STATE);
            files.finish(unpublished, id + ".seg");
        }
        long expected = previous.head();
        long pending = 0, orphanRows = 0;
        for (long id : found) {
            if (id == previous.head() - 1) continue;
            require(id == expected++ && id <= previous.tail() + 1);
            Segment segment = read(id);
            int offset = id == previous.head() ? previous.offset() : 0;
            require(offset < segment.rows().size());
            pending += segment.rows().size() - offset;
            if (id > previous.tail()) orphanRows = segment.rows().size();
        }
        require(expected > previous.tail() && pending == previous.admitted() - previous.confirmed() + orphanRows
                && (pending > 0 || previous.offset() == 0));
        if (temp) files.remove(STATE + ".tmp");
        if (found.contains(previous.head() - 1)) reclaim(previous.head() - 1);
        require(segmentBytes <= quota - 2L * MAX_STATE);
        boolean interrupted = previous.dirtySince() > 0;
        Long since = previous.unknownSince();
        Long until = previous.unknownUntil();
        if (interrupted) {
            long start = Math.min(previous.dirtySince(), now);
            long end = Math.max(previous.dirtySince(), now);
            since = since == null ? start : Math.min(since, start);
            until = until == null ? end : Math.max(until, end);
        }
        cursor = previous;
        commit(new Cursor(codec.target(), previous.head(), expected - 1, previous.offset(),
                Math.addExact(previous.admitted(), orphanRows), previous.confirmed(), now, since, until));
        status = Status.READY;
        refreshHead();
    }

    private long available() throws IOException {
        return Math.max(0, Files.getFileStore(files.directory()).getUsableSpace() - reserve);
    }

    private void commit(Cursor next) throws IOException {
        commit(next, null);
    }

    /** 两档均将磁盘补写证明同游标一次发布；严格档另纳入其他渠道及丢弃证据。 */
    private void commit(Cursor next, HistoryRecoveryMetrics.Range replay) throws IOException {
        var events = strict ? metrics.snapshot() : retained;
        if (replay != null) {
            var updated = new ArrayList<>(events);
            updated.removeIf(event -> Reason.DISK_REPLAY.name().equals(event.reason()));
            updated.add(replay.snapshot(Reason.DISK_REPLAY));
            events = List.copyOf(updated);
        }
        byte[] data = mapper.writeValueAsBytes(new Journal(next, events));
        require(data.length + HASH_BYTES <= MAX_STATE && segmentBytes <= quota - 2L * MAX_STATE);
        files.publish(STATE, data, cursor != null);
        cursor = next;
        retained = events;
        stateBytes = data.length + HASH_BYTES;
    }

    private Segment read(long sequence) throws IOException {
        var segment = mapper.readValue(files.read(sequence + ".seg", MAX_FRAME), Segment.class);
        require(segment.sequence() == sequence && codec.target().equals(segment.target())
                && !segment.rows().isEmpty() && segment.rows().size() <= 256);
        return segment;
    }

    /** 只接收可完整提交的前缀，返回零时上游仍拥有原始批次。 */
    synchronized int append(List<String> rows) {
        if (!writable() || rows.isEmpty()) return 0;
        try {
            long next = Math.addExact(cursor.tail(), 1);
            long budget = Math.min(quota - 2L * MAX_STATE - segmentBytes, available() - MAX_STATE);
            int count = Math.min(256, rows.size());
            byte[] data = null;
            while (count > 0 && next - cursor.head() < MAX_SEGMENTS) {
                data = mapper.writeValueAsBytes(new Segment(next, codec.target(), rows.subList(0, count)));
                if (data.length + HASH_BYTES <= Math.min(budget, MAX_FRAME)) break;
                count /= 2;
            }
            if (count == 0 || data == null) {
                if (status != Status.FULL) {
                    metrics.row(Reason.DISK_FULL, codec.decode(rows.get(0)));
                    log.warn("历史暂存空间、段数或额度不足，切换至其他有界补偿路径");
                }
                status = Status.FULL;
                return 0;
            }
            files.publish(next + ".seg", data, false);
            segmentBytes += data.length + HASH_BYTES;
            commit(new Cursor(cursor.target(), cursor.head(), next, cursor.offset(),
                    Math.addExact(cursor.admitted(), count), cursor.confirmed(), cursor.dirtySince(),
                    cursor.unknownSince(), cursor.unknownUntil()));
            metrics.disk.record(count, 0, 0);
            metrics.bytes.record(data.length + HASH_BYTES, 0, 0);
            status = Status.READY;
            if (next == cursor.head()) refreshHead();
            return count;
        } catch (IOException | RuntimeException failure) {
            block(Status.BLOCKED);
            return 0;
        } finally {
            update();
        }
    }

    private boolean writable() {
        return !closed && (status == Status.READY || status == Status.FULL);
    }

    synchronized Claim claim(int limit) {
        if (!writable() || cursor.tail() < cursor.head()) return null;
        try {
            Segment segment = read(cursor.head());
            int offset = cursor.offset();
            int end = Math.min(segment.rows().size(), offset + (strict ? Math.min(limit, STRICT_STEP) : limit));
            require(offset < end);
            List<HistoryWriteRequest> rows = new ArrayList<>();
            for (String json : segment.rows().subList(offset, end)) {
                HistoryWriteRequest row = codec.decode(json);
                require(codec.matches(row));
                rows.add(row);
            }
            return new Claim(segment.sequence(), offset, segment.rows().size(), List.copyOf(rows));
        } catch (IOException | RuntimeException failure) {
            block(Status.CORRUPT);
            update();
            return null;
        }
    }

    synchronized boolean confirm(Claim claim) {
        if (!writable()) return false;
        HistoryRecoveryMetrics.Range published = null;
        try {
            require(claim.sequence() == cursor.head() && claim.offset() == cursor.offset()
                    && !claim.rows().isEmpty() && (!strict || claim.rows().size() <= STRICT_STEP));
            int offset = Math.addExact(claim.offset(), claim.rows().size());
            long confirmed = Math.addExact(cursor.confirmed(), claim.rows().size());
            require(offset <= claim.total() && confirmed <= cursor.admitted());
            boolean complete = offset == claim.total();
            var candidate = metrics.prepareDiskReplay(claim.rows());
            commit(new Cursor(cursor.target(), complete ? claim.sequence() + 1 : claim.sequence(), cursor.tail(),
                    complete ? 0 : offset, cursor.admitted(), confirmed,
                    cursor.dirtySince(), cursor.unknownSince(), cursor.unknownUntil()), candidate);
            published = candidate;
            try {
                if (complete) reclaim(claim.sequence());
                refreshHead();
                status = Status.READY;
            } catch (IOException | RuntimeException cleanup) {
                // 检查点已提交，清理失败不能再把这一段记为待写。
                block(Status.CORRUPT);
            }
            return true;
        } catch (IOException | RuntimeException failure) {
            block(Status.BLOCKED);
            return false;
        } finally {
            // 文件发布失败不能增加已补写；发布后清理失败也不能撤销回执。锁内不做文件操作。
            synchronized (metrics) {
                if (published != null) {
                    metrics.publishDiskReplay(published);
                    metrics.disk.record(0, claim.rows().size(), claim.rows().size());
                }
                update();
            }
        }
    }

    private void refreshHead() throws IOException {
        oldest = first = last = null;
        if (cursor.head() > cursor.tail()) return;
        Segment segment = read(cursor.head());
        for (int i = cursor.offset(); i < segment.rows().size(); i++) {
            var row = codec.decode(segment.rows().get(i));
            require(codec.matches(row));
            if (oldest == null || oldest > row.getQueuedAt()) oldest = row.getQueuedAt();
            if (first == null || first > row.getEventTs()) first = row.getEventTs();
            if (last == null || last < row.getEventTs()) last = row.getEventTs();
        }
    }

    private void reclaim(long sequence) throws IOException {
        // 特别是崩溃遗留的上一段，不能仅凭文件名和游标删除未核验归属的数据。
        for (String json : read(sequence).rows()) require(codec.matches(codec.decode(json)));
        String name = sequence + ".seg";
        long size = files.size(name);
        files.remove(name);
        segmentBytes -= size;
        metrics.bytes.record(0, size, 0);
    }

    private void block(Status reason) {
        status = reason;
        metrics.event(reason == Status.TARGET_MISMATCH ? Reason.TARGET : Reason.CORRUPT, first == null ? 0 : first);
        log.error("历史磁盘暂存停止读写，保留现场，请核对目标、权限与检查点，状态={}", reason);
    }

    private void update() {
        boolean known = cursor != null && writable();
        Long used = known ? segmentBytes + stateBytes : null;
        Long remaining = known ? Math.max(0L, quota - 2L * MAX_STATE - segmentBytes) : null;
        Long pending = known ? cursor.admitted() - cursor.confirmed() : null;
        snapshot = new HistoryRecoverySnapshot.Disk(status.name(), quota, used, remaining, pending,
                oldest, first, last, known ? cursor.confirmed() : null, known ? cursor.head() - 1 : null,
                known ? cursor.offset() : null, cursor == null ? null : cursor.unknownSince(),
                cursor == null ? null : cursor.unknownUntil(),
                metrics.bytes.sample(known ? segmentBytes : null, quota - 2L * MAX_STATE, null, null, null).exhaustionSeconds(),
                metrics.disk.sample(pending, 0, oldest, first, last));
    }

    /** 即使丢弃发生在队列准入前，严格档也要周期性保存证据；读取诊断不做磁盘操作。 */
    synchronized void checkpointEvidence() {
        if (!writable()) return;
        try {
            if (strict && !metrics.snapshot().equals(retained)) commit(cursor);
        } catch (IOException | RuntimeException failure) {
            block(Status.BLOCKED);
        } finally {
            update();
        }
    }

    HistoryRecoverySnapshot.Disk snapshot() { return snapshot; }

    synchronized void close(boolean drained) {
        if (closed) return;
        try {
            if (writable() && !drained && strict) commit(cursor);
            if (writable() && drained) {
                commit(new Cursor(cursor.target(), cursor.head(), cursor.tail(), cursor.offset(),
                        cursor.admitted(), cursor.confirmed(), 0, cursor.unknownSince(), cursor.unknownUntil()));
            }
        } catch (IOException | RuntimeException failure) {
            block(Status.BLOCKED);
        } finally {
            closed = true;
            release();
        }
    }

    private void release() {
        if (files == null) return;
        try {
            files.close();
        } catch (IOException failure) {
            log.error("历史磁盘暂存目录锁释放失败");
        }
    }
}
