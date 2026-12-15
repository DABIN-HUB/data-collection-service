package com.wangbin.collector.core.alarm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wangbin.collector.common.domain.alert.AlertNotification.Delivery;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** 规则维护租约和通知窗口。采样线程只读不可变租约索引，不读写 Redis。 */
@Slf4j
@Component
public class AlarmNotificationPolicy {
    /** 固定一分钟统计窗口，按设备独立计算。 */
    private static final long WINDOW_MS = 60_000L;
    /** 第三十一条普通事件进入风暴，此后每三十条普通事件再发一次摘要。 */
    private static final int LIMIT = 30;
    /** 维护记录上限；容量不足时仅允许移除已经到期的最早记录。 */
    private static final int MAX_LEASES = 256;
    /** 保留最近设备窗口，容量不足不丢弃关键通知。 */
    private static final int MAX_DEVICES = 8192;
    /** 租约总账按现有运行状态前缀隔离，不记录采集值。 */
    private static final String LEDGER_SUFFIX = "maintenance:v1";
    /** 通过版本化的原文比较，在一个 Redis 命令中防止并发覆盖。 */
    private static final DefaultRedisScript<Long> REPLACE = new DefaultRedisScript<>("""
            local old = redis.call('GET', KEYS[1]) or ''
            if old ~= ARGV[1] then return 0 end
            redis.call('SET', KEYS[1], ARGV[2], 'EX', ARGV[3])
            return 1
            """, Long.class);
    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final AlarmStateProperties properties;
    private record WindowKey(String deviceId, String instanceKey) { }
    private final Map<WindowKey, Window> windows = new LinkedHashMap<>(128, 0.75f, true);
    private volatile Index index = new Index(null, Map.of(), 0);

    public AlarmNotificationPolicy(StringRedisTemplate redis, ObjectMapper mapper, AlarmStateProperties properties) {
        this.redis = redis;
        this.mapper = mapper;
        this.properties = properties;
    }

    /** 维护仅覆盖精确规则及原定义，服务端主体和权限不能由客户端提供。 */
    public record Lease(String id, String deviceId, String pointId, String ruleId, String signature,
                        String alarmId, String reason, String actor, String permission, long createdAt,
                        long expiresAt, Long cancelledAt, String cancelledBy) {
        public boolean active(long now) {
            return cancelledAt == null && now >= createdAt && now < expiresAt;
        }
    }

    public record Ledger(String revision, List<Lease> leases) { }
    private record Target(String deviceId, String pointId, String ruleId, String signature) { }
    private record Index(Ledger ledger, Map<Target, Lease> leases, long checkedAt) { }
    public record Decision(Delivery delivery, long windowCount) { }
    public record Statistics(String deviceId, long startAt, long raw, long critical, long suppressed, long grouped,
                             long summaries) { }
    public record Overview(String status, String revision, long serverTime, List<Lease> leases,
                           List<Statistics> windows, int threshold) { }

    /** 重启时恢复维护状态。过久未能核验时放行通知，不能沿用可能已撤销的静默。 */
    @Scheduled(fixedDelay = 5000)
    public synchronized void refresh() {
        if (!properties.isEnabled()) return;
        try {
            load(redis.opsForValue().get(key()));
        } catch (RuntimeException failure) {
            index = new Index(null, Map.of(), 0);
            log.warn("维护抑制读取失败，通知不再静默：{}", failure.getClass().getSimpleName());
        }
    }

    private void load(String raw) {
        try {
            Ledger ledger = raw == null ? new Ledger("0", List.of()) : mapper.readValue(raw, Ledger.class);
            if (ledger.leases().size() > MAX_LEASES || ledger.revision() == null) throw new IllegalStateException();
            Map<Target, Lease> leases = new HashMap<>();
            for (Lease lease : ledger.leases()) {
                leases.put(new Target(lease.deviceId(), lease.pointId(), lease.ruleId(), lease.signature()), lease);
            }
            index = new Index(ledger, Map.copyOf(leases), System.currentTimeMillis());
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("维护记录不能解析", failure);
        }
    }

    private String key() {
        String prefix = properties.getKeyPrefix();
        return prefix + (prefix.endsWith(":") ? "" : ":") + LEDGER_SUFFIX;
    }

    /** 原告警即使恢复仍可取消维护，取消必须指向原租约及所读版本。 */
    public synchronized Lease update(String revision, String actor, String permission, String cancelId,
                                     AlarmStateSnapshot target, String reason, int minutes) {
        if (!properties.isEnabled()) throw new IllegalStateException("未启用告警状态持久化");
        String raw = redis.opsForValue().get(key());
        load(raw);
        Ledger ledger = index.ledger();
        if (!ledger.revision().equals(revision)) throw new Conflict();
        long now = System.currentTimeMillis();
        List<Lease> records = new ArrayList<>(ledger.leases());
        Lease change;
        if (cancelId != null) {
            Lease old = records.stream().filter(item -> item.id().equals(cancelId) && item.active(now))
                    .findFirst().orElseThrow(Conflict::new);
            change = new Lease(old.id(), old.deviceId(), old.pointId(), old.ruleId(), old.signature(), old.alarmId(),
                    old.reason(), old.actor(), old.permission(), old.createdAt(), old.expiresAt(), now, actor);
            records.set(records.indexOf(old), change);
        } else {
            if (target == null || target.getRuleId() == null || target.getRuleId().isBlank()
                    || target.getRuleSignature() == null || critical(target.getLevel()) || minutes < 1 || minutes > 1440
                    || target.getInstanceKey() == null
                    || records.stream().anyMatch(item -> item.active(now) && item.deviceId().equals(target.getDeviceId())
                    && item.pointId().equals(target.getPointId()) && item.ruleId().equals(target.getRuleId())
                    && target.getRuleSignature().equals(item.signature()))) {
                throw new Conflict();
            }
            if (records.size() >= MAX_LEASES) {
                records.remove(records.stream().filter(item -> !item.active(now)).findFirst().orElseThrow(Conflict::new));
            }
            change = new Lease(UUID.randomUUID().toString(), target.getDeviceId(), target.getPointId(), target.getRuleId(),
                    target.getRuleSignature(), target.getAlarmId(), reason, actor, permission, now,
                    now + minutes * WINDOW_MS, null, null);
            records.add(change);
        }
        try {
            String next = mapper.writeValueAsString(new Ledger(UUID.randomUUID().toString(), records));
            Long result = redis.execute(REPLACE, List.of(key()), raw == null ? "" : raw, next,
                    Long.toString(Math.max(172800L, properties.getTtlSeconds())));
            if (Long.valueOf(0).equals(result)) throw new Conflict();
            if (!Long.valueOf(1).equals(result)) throw new IllegalStateException("维护提交结果不明");
            load(next);
            return change;
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("维护记录编码失败", failure);
        }
    }

    /** 冲突后必须重新读取，不自动延长或重提。 */
    public static final class Conflict extends RuntimeException { }

    public static boolean critical(String level) {
        return level != null && switch (level.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "CRITICAL", "ERROR", "FATAL", "HIGH", "MAJOR", "严重", "重要" -> true;
            default -> false;
        };
    }

    public boolean suppressed(AlarmStateSnapshot state, long now) {
        Index current = index;
        if (!available(current, now) || state == null || state.getInstanceKey() == null
                || state.getRuleSignature() == null || critical(state.getLevel())) return false;
        Lease lease = current.leases().get(new Target(state.getDeviceId(), state.getPointId(), state.getRuleId(),
                state.getRuleSignature()));
        return lease != null && lease.active(now);
    }

    private boolean available(Index current, long now) {
        return properties.isEnabled() && current.ledger() != null && now >= current.checkedAt()
                && now - current.checkedAt() <= 15000L;
    }

    public Decision decide(AlarmStateSnapshot state, boolean important) {
        long now = System.currentTimeMillis();
        WindowKey device = new WindowKey(state.getDeviceId(), state.getInstanceKey());
        long start = now - now % WINDOW_MS;
        boolean silent = !important && suppressed(state, now);
        synchronized (windows) {
            Window window = windows.get(device);
            if (window == null || window.start != start) {
                if (window == null && windows.size() >= MAX_DEVICES) windows.remove(windows.keySet().iterator().next());
                window = new Window(start);
                windows.put(device, window);
            }
            return window.accept(important, silent);
        }
    }

    public Overview overview(String deviceId) {
        refresh();
        Index current = index;
        long now = System.currentTimeMillis();
        boolean available = available(current, now);
        List<Statistics> stats;
        synchronized (windows) {
            // 对外契约每设备一行，按访问顺序仅展示最近收到事件的实例，不混算上一实例。
            Map<String, Statistics> latest = new HashMap<>();
            windows.forEach((key, window) -> {
                if ((deviceId == null || Objects.equals(key.deviceId(), deviceId))
                        && window.start <= now && window.start + WINDOW_MS > now) {
                    latest.put(key.deviceId(), window.snapshot(key.deviceId()));
                }
            });
            stats = List.copyOf(latest.values());
        }
        return new Overview(!properties.isEnabled() ? "disabled" : available ? "success" : "unavailable",
                available ? current.ledger().revision() : null, now,
                available ? current.ledger().leases().stream().filter(l -> deviceId == null || l.deviceId().equals(deviceId))
                        .sorted(Comparator.comparingLong(Lease::createdAt).reversed()).toList() : List.of(),
                stats.stream().sorted(Comparator.comparingLong(Statistics::raw).reversed()).limit(100).toList(), LIMIT);
    }

    private static final class Window {
        private final long start;

        private long raw;
        private long critical;
        private long suppressed;
        private long grouped;
        private long summaries;

        private Window(long start) { this.start = start; }

        private Decision accept(boolean important, boolean silent) {
            raw++;
            Delivery result = Delivery.DIRECT;
            if (important) {
                critical++;
            } else if (silent) {
                suppressed++;
                result = Delivery.SUPPRESSED;
            } else if (raw - critical - suppressed > LIMIT) {
                result = grouped++ % LIMIT == 0 ? Delivery.SUMMARY : Delivery.AGGREGATED;
                if (result == Delivery.SUMMARY) summaries++;
            }
            return new Decision(result, raw);
        }

        private Statistics snapshot(String deviceId) {
            return new Statistics(deviceId, start, raw, critical, suppressed, grouped, summaries);
        }
    }
}
