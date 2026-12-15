package com.wangbin.collector.api.application.diagnostic;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.core.rolling.RollingFileAppender;
import ch.qos.logback.core.rolling.TimeBasedRollingPolicy;
import com.wangbin.collector.core.cache.config.CacheMode;
import com.wangbin.collector.core.cache.config.CacheProperties;
import com.wangbin.collector.core.cache.constant.CacheMetricKeys;
import com.wangbin.collector.core.cache.manager.LocalCacheManager;
import com.wangbin.collector.core.cache.manager.RedisCacheManager;
import com.wangbin.collector.core.config.persistence.OperationJournal;
import com.wangbin.collector.storage.config.TdengineProperties;
import com.wangbin.collector.storage.service.TdengineCapacityReader;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.RedisClusterConnection;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.SQLException;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** 按需读取，固定六个采样槽。不遍历目录、不解析连接配置、不修改保留策略。 */
@Service
@RequiredArgsConstructor
public class DiagnosticCapacity {
    /** 配置卷的诊断预警线，不是实际空间配额或备份许可。 */
    private static final long CONFIG_RESERVE = 512L * 1024 * 1024;
    /** 过短的采样间隔不参与外推，超过一天的旧样本重新建基线。 */
    private static final long MIN_WINDOW_MS = 60_000L;
    /** 超过一天的历史读数不得代表近期趋势。 */
    private static final long MAX_WINDOW_MS = TimeUnit.DAYS.toMillis(1);
    private final DiagnosticReads reads;
    private final ObjectProvider<ConfigurationFile> configuration;
    private final ObjectProvider<LocalCacheManager> local;
    private final ObjectProvider<RedisCacheManager> redis;
    private final ObjectProvider<TdengineCapacityReader> historyReader;
    private final CacheProperties cache;
    private final TdengineProperties history;
    private final EnumMap<Area, Baseline> samples = new EnumMap<>(Area.class);
    /** 防止较早发起的并发读取清空或替换较新基线；不在锁内执行外部读取。 */
    private final EnumMap<Area, Long> lastProbe = new EnumMap<>(Area.class);

    /** 隔离启动模块的安装路径解析，路径不属于对外数据。 */
    public interface ConfigurationFile { Path current(); }
    public enum Area { APP, LOG, CONFIG, CACHE, REDIS, HISTORY }
    public enum Level { NORMAL, WARNING, CRITICAL, DISABLED, UNKNOWN, DENIED, UNAVAILABLE }
    /** 仅返回当前本地策略的观测值，供客户端比较假设值；不接受任何写入参数。 */
    public record LocalPolicy(Integer logPeriods, Long writeSeconds, Long accessSeconds) { }
    public record Reading(Area area, Level level, long at, String source, String policy, String advice,
                          Long capacity, Long used, Long available, Long fileBytes, Long windowMs,
                          Double growthPerDay, Double daysLeft, boolean trendSupported, LocalPolicy localPolicy) { }
    /** 来源身份仅在进程内比较，不下发文件路径、节点标识或连接信息。 */
    private record Observation(Area area, Level level, String source, String policy, String advice,
                               Long capacity, Long used, Long available, Long fileBytes, Object identity,
                               LocalPolicy localPolicy) { }
    private record Baseline(long nanos, Long capacity, long usage, Object identity) { }

    /** 依次定额读取，个别卷或中间件失败不将其他来源标为失败。 */
    public List<Reading> snapshot() {
        return java.util.Arrays.stream(Area.values()).map(this::probe).toList();
    }

    private Reading probe(Area area) {
        long started = System.nanoTime();
        if (area == Area.HISTORY && !history.isEnabled()) {
            return evaluate(started, missing(area, Level.DISABLED, "历史存储已关闭", "不适用", "需要历史记录时先评估外部容量。"));
        }
        Observation result;
        try {
            result = reads.read(900, () -> {
                try {
                    return switch (area) {
                        case APP -> disk(area, Path.of(".").toAbsolutePath().normalize(), "应用工作目录所在卷", "卷级清理策略未核实");
                        case LOG -> log();
                        case CONFIG -> config();
                        case CACHE -> cache();
                        case REDIS -> redis();
                        case HISTORY -> history();
                    };
                } catch (AccessDeniedException | SecurityException denied) {
                    return missing(area, Level.DENIED, "无权读取文件属性", "保留策略未核实", "请管理员核实服务账户授权，不要扩大目录权限。");
                } catch (IOException failure) {
                    return missing(area, Level.UNAVAILABLE, "文件或卷信息不可用", "保留策略未核实", "核对安装目录、挂载和服务身份。");
                } catch (RuntimeException failure) {
                    if (denied(failure)) return missing(area, Level.DENIED, "无权读取指标", "保留策略未核实", "请核实服务授权。");
                    throw failure;
                }
            });
        } catch (RuntimeException unavailable) {
            result = missing(area, Level.UNAVAILABLE, "读取失败或超时", "保留策略未核实", "重试读取并检查依赖可用性，容量风险未知。");
        }
        // 只有在时限内返回的观测才可更新基线，阻塞后迟到的驱动结果不得参与下一次预测。
        return evaluate(started, result);
    }

    private Observation config() throws IOException {
        var file = configuration.getIfAvailable();
        Path path = file == null ? null : file.current();
        if (path == null) return missing(Area.CONFIG, Level.UNKNOWN, "未定位当前配置库", "未知", "核实持久化模式和安装状态。");
        String source = "配置卷 · 文件仅主库，不含 WAL、备份";
        String policy = "配置不自动删除；管理审计上限 "
                + OperationJournal.RETAINED_EVENTS + " 条；512 MiB 是紧急阈值，不是已预留空间";
        return disk(Area.CONFIG, path, source, policy);
    }

    private Observation log() throws IOException {
        if (!(LoggerFactory.getILoggerFactory() instanceof LoggerContext context)
                || !(context.getLogger(Logger.ROOT_LOGGER_NAME).getAppender("FILE") instanceof RollingFileAppender<?> file)
                || !file.isStarted() || file.getFile() == null) {
            return missing(Area.LOG, Level.UNKNOWN, "未定位运行中的文件日志", "未知", "核对实际日志输出目标。");
        }
        String policy = "未确认滚动策略";
        LocalPolicy limits = null;
        if (file.getRollingPolicy() instanceof TimeBasedRollingPolicy<?> rolling && rolling.isStarted()) {
            int periods = rolling.getMaxHistory();
            if (periods >= 0) {
                limits = new LocalPolicy(periods, null, null);
                policy = periods > 0 ? "最多保留 " + periods + " 个滚动周期，大小限制可能提前裁剪" : "未设置按周期裁剪上限";
            }
        }
        return disk(Area.LOG, Path.of(file.getFile()), "日志卷 · 文件仅当前活动日志", policy, limits);
    }

    private Observation disk(Area area, Path target, String source, String policy) throws IOException {
        return disk(area, target, source, policy, null);
    }

    private Observation disk(Area area, Path target, String source, String policy, LocalPolicy limits) throws IOException {
        var attrs = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (area == Area.APP ? !attrs.isDirectory() : !attrs.isRegularFile()) throw new IOException();
        var store = Files.getFileStore(target);
        long total = store.getTotalSpace();
        long free = store.getUnallocatedSpace();
        long usable = store.getUsableSpace();
        if (total <= 0 || free < 0 || free > total || usable < 0 || usable > total) throw new IOException();
        if (store.isReadOnly()) return missing(area, Level.DENIED, source, policy, "卷为只读，先核对挂载状态。");
        if (area == Area.CONFIG && (!Files.isWritable(target) || !Files.isWritable(target.toAbsolutePath().getParent()))) {
            return missing(area, Level.DENIED, source, policy, "配置主库或目录不可写，请核实服务身份与挂载权限，勿删除主库或 WAL。");
        }
        return new Observation(area, Level.NORMAL, source, policy, switch (area) {
            case CONFIG -> "优先保障配置空间，核对备份预检；勿删除主库、WAL 或安装凭据。";
            case LOG -> "先核实归档与保留要求，再由管理员处理过期日志。";
            default -> "检查同卷增长和可扩容空间，不自动清理。";
        }, total, total - free, usable, area == Area.APP ? null : attrs.size(), store, limits);
    }

    private Observation cache() {
        if (cache.getType() == CacheMode.REDIS) return missing(Area.CACHE, Level.DISABLED,
                "仅启用 Redis 缓存", "本地缓存不适用", "请查看 Redis 节点容量。");
        var manager = local.getIfAvailable();
        if (manager == null) return missing(Area.CACHE, Level.UNKNOWN, "未装配本地缓存", "未知", "核对当前缓存模式。");
        var stats = manager.getStatistics();
        var active = manager.getCache();
        if (!Boolean.TRUE.equals(stats.get(CacheMetricKeys.INITIALIZED)) || active == null) throw new IllegalStateException();
        // 通用 size() 异常时会回退到零，诊断直接读取正在运行的同一实例，失败不能当成空缓存。
        long used = active.estimatedSize();
        var policy = active.policy();
        var eviction = policy.eviction().orElseThrow();
        long total = eviction.getMaximum();
        if (eviction.isWeighted() || total <= 0 || used < 0) throw new IllegalStateException();
        long write = policy.expireAfterWrite().orElseThrow().getExpiresAfter(TimeUnit.SECONDS);
        long access = policy.expireAfterAccess().orElseThrow().getExpiresAfter(TimeUnit.SECONDS);
        return new Observation(Area.CACHE, Level.NORMAL, "本地缓存 · 估算条目数",
                "写后 " + write + " 秒、访问后 " + access + " 秒过期，以先到者为准",
                "检查淘汰与过期情况，条目上限不是物理内存限额。", total, used,
                Math.max(0, total - used), null, active, new LocalPolicy(null, write, access));
    }

    private Observation redis() {
        if (cache.getType() == CacheMode.LOCAL) return missing(Area.REDIS, Level.DISABLED,
                "仅启用本地缓存", "Redis 缓存不适用", "不代表其他 Redis 用途也已关闭。");
        var manager = redis.getIfAvailable();
        if (manager == null) return missing(Area.REDIS, Level.UNKNOWN, "未装配 Redis 缓存", "未知", "核对缓存模式。");
        String policy = "缓存默认过期 " + cache.getRedis().getDefaultExpire() + " 秒，不代表所有键的生命周期";
        // 与缓存写入使用同一个连接工厂。不调用含全键空间计数的统计，也不将多节点值合成单机容量。
        var factory = manager.getRedisTemplate().getConnectionFactory();
        if (factory == null) return missing(Area.REDIS, Level.UNKNOWN, "无法定位缓存连接", policy, "请在缓存侧核实容量。");
        try (var connection = factory.getConnection()) {
            if (connection instanceof RedisClusterConnection) {
                return missing(Area.REDIS, Level.UNKNOWN, "Redis 集群 · 无单节点容量依据", policy, "请逐节点核实内存和淘汰策略。");
            }
            var memory = connection.serverCommands().info("memory");
            if (memory == null) throw new IllegalStateException();
            long used = Long.parseLong(memory.getProperty("used_memory"));
            long max = Long.parseLong(memory.getProperty("maxmemory"));
            if (used < 0 || max < 0) throw new IllegalStateException();
            String eviction = memory.getProperty("maxmemory_policy", "");
            policy += eviction.matches("noeviction|(?:allkeys|volatile)-(?:lru|lfu|random)|volatile-ttl")
                    ? "；节点淘汰策略 " + eviction : "；节点淘汰策略未核实";
            String runId = redisIdentity(connection);
            String source = "Redis 当前节点内存 · 非本机磁盘" + (runId == null ? "；节点身份未知，不外推" : "");
            return new Observation(Area.REDIS, max == 0 ? Level.UNKNOWN : Level.NORMAL, source, policy,
                    (max == 0 ? "节点未设内存上限，实际可用空间未知。" : "核对节点限额与淘汰策略。") + "勿手工删除消息键。",
                    max == 0 ? null : max, used, max == 0 ? null : Math.max(0, max - used), null,
                    runId, null);
        } catch (RuntimeException unavailable) {
            if (denied(unavailable)) return missing(Area.REDIS, Level.DENIED, "Redis 指标访问被拒绝", policy, "请核实指标只读权限。");
            return missing(Area.REDIS, Level.UNAVAILABLE, "远端内存读数不可用", policy, "核实 Redis 连接和指标读取权限。");
        }
    }

    /** 无法确认进程身份时保留内存观测，但不跨重启或切主拼接趋势。 */
    private String redisIdentity(RedisConnection connection) {
        try {
            var server = connection.serverCommands().info("server");
            String runId = server == null ? "" : server.getProperty("run_id", "");
            return runId.matches("[0-9a-fA-F]{40}") ? runId : null;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private Observation history() {
        String source = "TDengine · 目标库元数据";
        String advice = "远端磁盘总量、已用和可用空间未知，请在库侧核实空间与备份；仅查看，不清理历史。";
        String configured = history.isAutoCreate() && history.getKeepDays() > 0
                ? "；建库参数 " + history.getKeepDays() + " 天不代表现库策略" : "";
        var reader = historyReader.getIfAvailable();
        if (reader == null) return missing(Area.HISTORY, Level.UNKNOWN, source, "未装配只读能力，实际 KEEP 未核实" + configured, advice);
        try {
            var result = reader.observe();
            String policy = switch (result.state()) {
                case CONFIRMED -> "现库 KEEP（保留时长原值）" + result.keep() + "；不代表实际数据覆盖期";
                case NO_MAPPER -> "未定位历史库会话，实际 KEEP 未核实";
                case INVALID_TARGET -> "目标库无法唯一核对，实际 KEEP 未核实";
                case NOT_VISIBLE -> "未读到可见目标库，实际 KEEP 未核实";
                case UNRECOGNIZED -> "现库 KEEP 缺失或格式不受支持";
            };
            return missing(Area.HISTORY, Level.UNKNOWN, source, policy + configured, advice);
        } catch (RuntimeException failure) {
            boolean denied = denied(failure);
            return missing(Area.HISTORY, denied ? Level.DENIED : Level.UNAVAILABLE, source,
                    (denied ? "读取权限不足" : "元数据读取失败，请核实连接及版本支持") + "，实际 KEEP 未核实" + configured, advice);
        }
    }

    /** 只识别明确的授权拒绝；无结果、连接失败和版本不支持不推断为无权限。 */
    private static boolean denied(Throwable failure) {
        for (int depth = 0; failure != null && depth < 8; depth++, failure = failure.getCause()) {
            if (failure instanceof SecurityException || failure instanceof AccessDeniedException) return true;
            if (failure instanceof SQLException sql && ("42501".equals(sql.getSQLState()) || "28000".equals(sql.getSQLState()))) return true;
            String message = Objects.toString(failure.getMessage(), "").toLowerCase(Locale.ROOT);
            if (message.contains("noperm") || message.contains("permission denied") || message.contains("access denied")
                    || message.contains("insufficient privilege") || message.contains("no privilege")) return true;
        }
        return false;
    }

    private Observation missing(Area area, Level level, String source, String policy, String advice) {
        return new Observation(area, level, source, policy, advice, null, null, null, null, null, null);
    }

    /** 磁盘取整卷可用空间的净减少，缓存按真实已用量变化；未设额度仍可观察增长，但不能估算耗尽时间。 */
    private synchronized Reading evaluate(long started, Observation value) {
        Area area = value.area();
        Long last = lastProbe.get(area);
        boolean outdated = last != null && started - last < 0;
        if (outdated) {
            value = missing(area, Level.UNKNOWN, "并发采样结果已过期", "本次策略未核实", "请重新读取，不沿用旧预测。");
        } else {
            lastProbe.put(area, started);
        }
        Long total = value.capacity();
        Long available = value.available();
        long now = System.nanoTime();
        Long window = null;
        Double growth = null;
        Double days = null;
        long reserve = area == Area.CONFIG ? CONFIG_RESERVE : 0;
        if (value.identity() == null || value.used() == null) {
            if (!outdated) samples.remove(area);
        } else {
            long usage = area == Area.CACHE || area == Area.REDIS ? value.used() : total - available;
            Baseline previous = samples.get(area);
            long elapsed = previous == null ? 0 : TimeUnit.NANOSECONDS.toMillis(now - previous.nanos());
            boolean comparable = previous != null && previous.identity().equals(value.identity())
                    && Objects.equals(total, previous.capacity()) && elapsed >= 0 && elapsed <= MAX_WINDOW_MS;
            if (comparable && elapsed >= MIN_WINDOW_MS) {
                window = elapsed;
                growth = (usage - previous.usage()) * (double) MAX_WINDOW_MS / elapsed;
                if (growth > 0 && available != null) days = Math.max(0, available - reserve) / growth;
            }
            if (!comparable || window != null) samples.put(area, new Baseline(now, total, usage, value.identity()));
        }
        Level level = value.level();
        if (total != null && available != null) {
            double remaining = (double) available / total;
            if (remaining <= 0.05 || available <= reserve || (days != null && days <= 1)) level = Level.CRITICAL;
            else if (remaining <= 0.15 || (days != null && days <= 7)) level = Level.WARNING;
        }
        return new Reading(area, level, System.currentTimeMillis(), value.source(), value.policy(), value.advice(),
                total, value.used(), available, value.fileBytes(), window, growth, days, value.identity() != null, value.localPolicy());
    }
}
