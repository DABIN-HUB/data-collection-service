package com.wangbin.collector.api.application.diagnostic;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wangbin.collector.api.application.BuildOriginApplicationService;
import com.wangbin.collector.api.application.diagnostic.DiagnosticTimeline.Basis;
import com.wangbin.collector.api.application.diagnostic.DiagnosticTimeline.Source;
import com.wangbin.collector.api.application.diagnostic.DiagnosticTimeline.Timeline;
import com.wangbin.collector.core.config.persistence.OperationJournal;
import com.wangbin.collector.core.config.persistence.SqliteConfigService;
import com.wangbin.collector.core.config.persistence.SqliteConfigService.DiagnosticCounts;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** 预览冻结的就是获准下载的字节，不落盘，也不接受客户端提供的文件、摘要内容或扩展。 */
@Service
@RequiredArgsConstructor
public class DiagnosticPackages {
    /** 同时限制未压缩内容和最终压缩包。 */
    private static final int MAX_BYTES = 256 * 1024;
    /** 每个进程最多保留 16 份单次预览。 */
    private static final int PREVIEW_LIMIT = 16;
    /** 用单调时钟校验有效期，墙钟时间仅供界面提示。 */
    private static final long TTL_MS = 120_000L;
    private final DiagnosticTimeline timelines;
    private final DiagnosticReads reads;
    private final BuildOriginApplicationService builds;
    private final ObjectProvider<SqliteConfigService> storage;
    private final ObjectMapper mapper;
    private final Map<String, Pending> pending = new HashMap<>();

    public record Subject(String actor, List<String> scopes, boolean auditAllowed) { }
    public record Part(String name, int bytes, String sha256) { }
    public record Preview(String handle, String deviceId, String revision, long fromMs, long toMs, long expiresAt,
                          int events, List<Part> files, List<String> notices, int bytes, String sha256,
                          String backendVersion, String webVersion, DiagnosticCounts configuration) { }
    public record Download(String deviceId, String sha256, byte[] archive) { }
    private record Pending(Subject owner, String deviceId, String revision, long created, String digest, byte[] zip) { }
    private record SafeEvent(long at, Source source, String kind, Basis basis, String generation, String point,
                             String revision, Long durationMs, boolean unresolved) { }
    private record Summary(long generatedAt, long fromMs, long toMs, String revision, String webVersion,
                           String backendVersion, DiagnosticCounts configuration,
                           DiagnosticTimeline.Capability capability, DiagnosticTimeline.Quality quality,
                           List<String> notices) { }
    private record Manifest(int format, String target, List<Part> files) { }

    /** 只投影固定分类、计数、时间和包内点位代号；无日志原文、设备原件、请求标识和原始值。 */
    public Preview preview(Subject subject, String id, int hours, Long end, boolean auditGap) {
        var timeline = timelines.query(id, hours, end, subject.auditAllowed(), auditGap);
        return reads.read(1100, () -> prepare(subject, timeline));
    }

    private Preview prepare(Subject subject, Timeline timeline) {
        var notices = new ArrayList<>(timeline.notices());
        String version = null;
        try {
            var build = builds.read();
            if ("ENTRY_MATCHED".equals(build.status()) && build.origin() != null
                    && build.origin().desktopVersion().matches("[0-9]{1,8}(?:\\.[0-9]{1,8}){1,3}")) {
                version = build.origin().desktopVersion();
            }
        } catch (RuntimeException unavailable) {
            version = null;
        }
        if (version == null) notices.add("未取得可核验的随包控制台版本。");
        String backend = builds.backendVersion().orElse(null);
        if (backend == null) notices.add("未取得后端内部构建版本，不以发行标签或控制台版本代替。");
        DiagnosticCounts counts;
        try {
            counts = storage.getObject().diagnosticCounts(timeline.deviceId(), Long.parseLong(timeline.revision())).orElse(null);
        } catch (RuntimeException unavailable) {
            counts = null;
        }
        if (counts == null) notices.add("未取得该修订的配置统计，点位总数、启用数和连接配置状态未知。");

        if (timeline.capability() == null) notices.add("缺少协议能力摘要。");
        if (timeline.events().isEmpty()) notices.add("时间窗内没有可关联证据，不代表无异常。");
        Map<String, String> aliases = new HashMap<>();
        var events = timeline.events().stream().map(e -> new SafeEvent(e.at(), e.source(), e.kind(), e.basis(),
                e.generation(), e.pointId() == null ? null : aliases.computeIfAbsent(e.pointId(), key -> "P" + (aliases.size() + 1)),
                e.revision(), e.durationMs(), e.unresolved())).toList();
        var summary = new Summary(timeline.generatedAt(), timeline.fromMs(), timeline.toMs(), timeline.revision(),
                version, backend, counts, timeline.capability(), timeline.quality(), List.copyOf(notices));
        List<Part> files = new ArrayList<>();
        LimitedBuffer archive = new LimitedBuffer(MAX_BYTES);
        try (ZipOutputStream zip = new ZipOutputStream(archive)) {
            add(zip, files, "summary.json", summary);
            add(zip, files, "timeline.json", events);
            add(zip, files, "manifest.json", new Manifest(1, "D1", List.copyOf(files)));
        } catch (IOException failure) {
            throw new IllegalStateException("诊断包生成失败");
        }
        byte[] bytes = archive.toByteArray();
        String digest = hash(bytes);
        String handle = UUID.randomUUID().toString();
        synchronized (pending) {
            expire();
            if (pending.size() >= PREVIEW_LIMIT || Thread.currentThread().isInterrupted()) throw new IllegalStateException();
            pending.put(handle, new Pending(subject, timeline.deviceId(), timeline.revision(), System.nanoTime(), digest, bytes));
        }
        return new Preview(handle, timeline.deviceId(), timeline.revision(), timeline.fromMs(), timeline.toMs(),
                System.currentTimeMillis() + TTL_MS, events.size(), List.copyOf(files), summary.notices(), bytes.length,
                digest, backend, version, counts);
    }

    /** 原子消费一次，审计和持久修订均核实后才放行；不将生成回执宣称为客户端已保存。 */
    public Download release(Subject subject, String id, String handle, String sha256, boolean confirmed) {
        Pending selected;
        synchronized (pending) {
            expire();
            selected = pending.get(handle);
            if (!confirmed || selected == null || !selected.owner().equals(subject) || !selected.deviceId().equals(id)
                    || !selected.digest().equals(sha256)) throw new IllegalArgumentException("预览无效");
            pending.remove(handle);
        }
        var identity = OperationJournal.Context.current();
        if (!identity.actor().equals(subject.actor())) throw new IllegalStateException();
        reads.read(1000, () -> {
            timelines.requireRevision(id, selected.revision());
            return selected.revision();
        });
        // 修订复核也消耗有效期；已过期的预览不得先写入放行受理记录。
        if (expired(selected)) throw new IllegalStateException();
        storage.getObject().recordOperation(identity, id, "DiagnosticPackage.RELEASE", OperationJournal.Result.ACCEPTED);
        if (expired(selected)) throw new IllegalStateException();
        return new Download(id, sha256, selected.zip());
    }

    private void expire() { pending.values().removeIf(this::expired); }

    private boolean expired(Pending item) {
        return System.nanoTime() - item.created() >= TimeUnit.MILLISECONDS.toNanos(TTL_MS);
    }

    private void add(ZipOutputStream zip, List<Part> parts, String name, Object content) throws IOException {
        LimitedBuffer raw = new LimitedBuffer(MAX_BYTES - parts.stream().mapToInt(Part::bytes).sum());
        mapper.writeValue(raw, content);
        byte[] bytes = raw.toByteArray();
        zip.putNextEntry(new ZipEntry(name));
        zip.write(bytes);
        zip.closeEntry();
        parts.add(new Part(name, bytes.length, hash(bytes)));
    }

    private static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("缺少摘要算法");
        }
    }

    /** 写入前检查，不先构造无限长的 JSON 字符串。 */
    private static final class LimitedBuffer extends ByteArrayOutputStream {
        private final int limit;
        LimitedBuffer(int limit) { this.limit = limit; }
        @Override public synchronized void write(int value) {
            if (count >= limit) throw new IllegalStateException("诊断包超限");
            super.write(value);
        }
        @Override public synchronized void write(byte[] bytes, int offset, int length) {
            if (length > limit - count) throw new IllegalStateException("诊断包超限");
            super.write(bytes, offset, length);
        }
    }
}
