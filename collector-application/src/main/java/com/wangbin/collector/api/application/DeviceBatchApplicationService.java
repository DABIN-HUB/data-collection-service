package com.wangbin.collector.api.application;

import com.wangbin.collector.core.collector.CollectionService;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.StartOperation;
import com.wangbin.collector.core.collector.runtime.DeviceRuntimePhase;
import com.wangbin.collector.core.collector.runtime.DeviceRuntimeSnapshot;
import com.wangbin.collector.core.collector.scheduler.CollectionScheduler;
import com.wangbin.collector.core.collector.scheduler.SchedulerRuntimeState;
import com.wangbin.collector.core.config.manager.ConfigManager;
import com.wangbin.collector.core.config.manager.ConfigSyncService;
import com.wangbin.collector.core.config.persistence.ConfigurationConflictException;
import com.wangbin.collector.core.config.persistence.DeviceRecovery;
import com.wangbin.collector.core.config.persistence.DeviceRecovery.Intent;
import com.wangbin.collector.core.config.persistence.DeviceRecovery.Outcome;
import com.wangbin.collector.core.config.persistence.OperationJournal;
import com.wangbin.collector.core.config.persistence.SqliteConfigService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** 每次 HTTP 交接仅限一台冻结设备，无后台队列；取消后不再发下一台。 */
@Service
@RequiredArgsConstructor
public class DeviceBatchApplicationService {
    /** 一次仅查询一页轻量根记录，多取一条判断是否还有下一页。 */
    private static final int PAGE_SIZE = 200;
    /** 同进程同时执行的批量单项上限，不占用手动停采额度。 */
    private static final int MAX_ACTIVE = 3;
    /** 启动与恢复共用最小发起间隔。 */
    private static final long START_GAP = TimeUnit.MILLISECONDS.toNanos(300);
    /** 仅上次明确启动且确认运行的设备可列为重启恢复候选。 */
    private static final Set<String> RECOVERABLE = Set.of(Outcome.WAITING_FIRST_SAMPLE.name(),
            Outcome.RUNNING.name(), Outcome.READY.name());
    private final ObjectProvider<SqliteConfigService> storage;
    private final DeviceIntentRecorder recorder;
    private final CollectionService collection;
    private final CollectionScheduler scheduler;
    private final SchedulerRuntimeState state;
    private final ConfigManager configuration;
    private final ConfigSyncService sync;
    private final Semaphore capacity = new Semaphore(MAX_ACTIVE);
    private long nextStart = System.nanoTime();

    public enum Action { START, STOP, REFRESH, RECOVER }
    public enum Status { NOT_EXECUTED, REJECTED, UNKNOWN, ALREADY_RUNNING, ACCEPTED,
        WAITING_FIRST_SAMPLE, READY, STOPPED, REFRESHED, FAILED }

    /** 长整型作为字符串传输，持久序号、运行意图和进程内代次不能互换。 */
    public record Target(String deviceId, String source, String incarnation, String revision, String sequence,
                         String runtimeStartedAt, String runtimeIntent, String generation, String actorId) { }
    public record Item(Target target, String name, String intent, String previousRevision, String outcome,
                       long recordedMs, DeviceRuntimePhase phase, String advice, List<Action> actions) { }
    public record Page(List<Item> items, String next) { }
    public record Receipt(String deviceId, Action action, Status status, String message) { }

    /** 用户权限以及站点对等价单设备路径的附加限制，均由当前请求解析。 */
    @FunctionalInterface
    public interface Access {
        boolean allowed(String id, String source, Action action);
    }

    public Page page(String after, String actor, Access access) {
        var service = store();
        List<DeviceRecovery> rows = service.recoveryDevices(after, PAGE_SIZE + 1);
        String previousSession = recorder.previousSession(service);
        List<Item> items = new ArrayList<>();
        for (DeviceRecovery row : rows.stream().limit(PAGE_SIZE).toList()) {
            if (!validSource(row)) continue;
            List<Action> allowed = List.of(Action.values()).stream()
                    .filter(action -> access.allowed(row.deviceId(), row.source(), action)).toList();
            if (allowed.isEmpty()) continue;
            // 只读调度投影，不为停止设备读取全部点位、连接或装载上下文。
            try {
                items.add(describe(row, actor, allowed, previousSession));
            } catch (RuntimeException unavailable) {
                items.add(new Item(target(row, actor, null, -1), row.deviceName(), row.intent(),
                        previous(row), row.outcome(), row.recordedMs(), null, "状态不明，请重新核对", List.of()));
            }
        }
        return new Page(List.copyOf(items), rows.size() > PAGE_SIZE ? rows.get(PAGE_SIZE - 1).deviceId() : null);
    }

    private Item describe(DeviceRecovery row, String actor, List<Action> allowed, String previousSession) {
        String id = row.deviceId();
        long revision = state.getIntentRevision(id);
        var runtime = scheduler.getDeviceRuntimeSnapshot(id);
        if (runtime == null || !id.equals(runtime.deviceId()) || runtime.phase() == null
                || revision != state.getIntentRevision(id)) throw new ConfigurationConflictException();
        boolean active = runtime.running() || runtime.starting() || runtime.reconnecting();
        boolean stopped = !active && !runtime.connected() && runtime.phase() == DeviceRuntimePhase.STOPPED
                && state.getDesiredState(id) == SchedulerRuntimeState.DesiredState.STOPPED;
        String advice;
        boolean candidate = false;
        if (active) advice = "已在运行或启动中，不重复启动";
        else if (!stopped) advice = "当前状态不确定，请先核对";
        else if (row.sequence() == 0) advice = "没有上次启停记录";
        else if (!row.sameInstance()) advice = "设备实例已变化，请核对后手动启动";
        else if (Intent.STOP.name().equals(row.intent())) advice = "已主动停止，不恢复";
        else if (row.revision() != row.previousRevision()) advice = "配置已变更，请核对后手动启动";
        else if (!Intent.START.name().equals(row.intent()) || row.outcome() == null || !RECOVERABLE.contains(row.outcome())) {
            advice = "上次运行未确认，请先排查";
        } else if (revision != 0 || row.recordedMs() <= 0 || row.recordedMs() >= runtime.getRuntimeStartedAt()) {
            advice = "本次服务已有操作或时间无法核实";
        } else if (previousSession == null || !previousSession.equals(row.confirmedSession())) {
            advice = "上次启停记录不完整，无法排除人工停止，请核对后手动启动";
        } else if (!allowed.contains(Action.RECOVER)) advice = "未获恢复授权";
        else {
            candidate = true;
            advice = "配置未变，可勾选恢复";
        }
        List<Action> actions = new ArrayList<>();
        if (candidate) actions.add(Action.RECOVER);
        if (stopped && allowed.contains(Action.START)) actions.add(Action.START);
        if (allowed.contains(Action.STOP)) actions.add(Action.STOP);
        if (allowed.contains(Action.REFRESH)) actions.add(Action.REFRESH);
        return new Item(target(row, actor, runtime, revision), row.deviceName(), row.intent(), previous(row),
                row.outcome(), row.recordedMs(), runtime.phase(), advice, List.copyOf(actions));
    }

    private String previous(DeviceRecovery row) {
        return row.sequence() == 0 ? null : Long.toString(row.previousRevision());
    }

    private Target target(DeviceRecovery row, String actor, DeviceRuntimeSnapshot runtime, long revision) {
        return new Target(row.deviceId(), row.source(), row.incarnation(), Long.toString(row.revision()),
                Long.toString(row.sequence()), runtime == null ? null : Long.toString(runtime.getRuntimeStartedAt()),
                Long.toString(revision), runtime == null ? null : Long.toString(runtime.generation()), actor);
    }

    public Receipt execute(String id, Action action, Target expected, Access access) {
        String actor = OperationJournal.Context.current().actor();
        if (expected == null || !id.equals(expected.deviceId()) || !actor.equals(expected.actorId())
                || !access.allowed(id, expected.source(), action)) {
            return new Receipt(id, action, Status.REJECTED, "身份、目标或权限已变更，请重新核对");
        }
        if (!capacity.tryAcquire()) return busy(id, action);
        try {
            return checked(id, action, expected, access);
        } catch (ConfigurationConflictException stale) {
            return new Receipt(id, action, Status.REJECTED, "设备、配置或启停意图已变化，请重新读取");
        } catch (RuntimeException uncertain) {
            return new Receipt(id, action, Status.UNKNOWN, "无法确认操作结果，请回读，不要重复提交");
        } finally {
            capacity.release();
        }
    }

    private Receipt checked(String id, Action action, Target expected, Access access) {
        DeviceRecovery row = store().recoveryDevice(id).orElseThrow(ConfigurationConflictException::new);
        if (!validSource(row) || !access.allowed(id, row.source(), action)
                || !configuration.isPersistedConfigurationDevice(id)) throw new ConfigurationConflictException();
        String previousSession = action == Action.RECOVER ? recorder.previousSession(store()) : null;
        Item now = describe(row, expected.actorId(), List.of(action), previousSession);
        if (!expected.equals(now.target())) {
            if ((action == Action.START || action == Action.RECOVER)
                    && row.incarnation().equals(expected.incarnation()) && row.source().equals(expected.source())
                    && now.target().revision().equals(expected.revision())
                    && now.target().runtimeStartedAt().equals(expected.runtimeStartedAt())
                    && scheduler.isDeviceRunning(id)) {
                return new Receipt(id, action, Status.ALREADY_RUNNING, "当前设备已运行，旧选择未执行");
            }
            throw new ConfigurationConflictException();
        }
        if (!now.actions().contains(action)) {
            if (now.phase() != DeviceRuntimePhase.STOPPED && now.phase() != DeviceRuntimePhase.FAILED) {
                return new Receipt(id, action, Status.ALREADY_RUNNING, "已在运行或启动中，未重复启动");
            }
            return new Receipt(id, action, Status.REJECTED, now.advice());
        }
        long revision = Long.parseLong(expected.runtimeIntent());
        if (action == Action.REFRESH) {
            if (!row.equals(store().recoveryDevice(id).orElse(null)) || state.getIntentRevision(id) != revision) {
                throw new ConfigurationConflictException();
            }
            boolean refreshed = configuration.refreshDeviceConfig(id);
            return new Receipt(id, action, refreshed ? Status.REFRESHED : Status.FAILED,
                    refreshed ? "已刷新配置，未发出启动命令" : "刷新失败，请核对配置");
        }
        Intent intent = action == Action.STOP ? Intent.STOP : Intent.START;
        if (intent == Intent.START && !reserveStart()) return busy(id, action);
        StartOperation operation = intent == Intent.START ? StartOperation.create(id) : null;
        var result = recorder.execute(id, intent, row, revision, operation, () -> {
            if (intent == Intent.STOP) return collection.stopDevice(id);
            return ConfigManager.CONFIG_SOURCE_LOCAL.equals(row.source())
                    ? collection.startLocalDevice(id, operation) : collection.startDevice(id, operation);
        });
        if (!result.recorded()) return new Receipt(id, action, Status.UNKNOWN, "回执未确认或被新操作取代，请回读");
        return switch (DeviceIntentRecorder.outcome(intent, result.accepted(), result.runtime())) {
            case STOPPED -> new Receipt(id, action, Status.STOPPED, "已停止采集");
            case READY -> new Receipt(id, action, Status.READY, "本代已有有效首采并就绪");
            case WAITING_FIRST_SAMPLE -> new Receipt(id, action, Status.WAITING_FIRST_SAMPLE, "等待有效首采");
            case STARTING, RUNNING -> new Receipt(id, action, Status.ACCEPTED, "已受理，请核对后续采集状态");
            case FAILED -> new Receipt(id, action, Status.FAILED, "操作未完成，请核对配置、连接和运行状态");
            default -> new Receipt(id, action, Status.UNKNOWN, "状态无法确认，请回读");
        };
    }

    private boolean validSource(DeviceRecovery row) {
        if (ConfigManager.CONFIG_SOURCE_LOCAL.equals(row.source())) {
            return row.scope() == null || row.scope().isBlank() || ConfigManager.LOCAL_SOURCE_SCOPE.equals(row.scope());
        }
        return ConfigManager.CONFIG_SOURCE_REMOTE.equals(row.source()) && row.scope() != null
                && row.scope().startsWith(ConfigManager.REMOTE_SOURCE_SCOPE_PREFIX) && row.scope().equals(sync.getSourceScope());
    }

    /** 过载明确回执未执行，不占线程睡眠，不在服务端重放。 */
    private synchronized boolean reserveStart() {
        long now = System.nanoTime();
        if (now - nextStart < 0) return false;
        nextStart = now + START_GAP;
        return true;
    }

    private Receipt busy(String id, Action action) {
        return new Receipt(id, action, Status.NOT_EXECUTED, "批量操作繁忙，本项尚未执行");
    }

    private SqliteConfigService store() {
        SqliteConfigService service = storage.getIfAvailable();
        if (service == null) throw new IllegalStateException("配置库不可用");
        return service;
    }
}
