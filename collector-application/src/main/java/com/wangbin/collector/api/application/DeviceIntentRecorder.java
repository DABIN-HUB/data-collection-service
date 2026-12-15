package com.wangbin.collector.api.application;

import com.wangbin.collector.core.collector.CollectionService;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.StartOperation;
import com.wangbin.collector.core.collector.runtime.DeviceRuntimePhase;
import com.wangbin.collector.core.collector.runtime.DeviceRuntimeSnapshot;
import com.wangbin.collector.core.collector.scheduler.DeviceLifecycleCoordinator.StartAfterConfigSaveResult;
import com.wangbin.collector.core.collector.scheduler.SchedulerRuntimeState;
import com.wangbin.collector.core.config.manager.ConfigManager;
import com.wangbin.collector.core.config.persistence.ConfigurationConflictException;
import com.wangbin.collector.core.config.persistence.DeviceRecovery;
import com.wangbin.collector.core.config.persistence.DeviceRecovery.Intent;
import com.wangbin.collector.core.config.persistence.DeviceRecovery.Outcome;
import com.wangbin.collector.core.config.persistence.OperationJournal;
import com.wangbin.collector.core.config.persistence.SqliteConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** 显式单台和批量启停共用的入口。内部维护、停机、配置事件均不经此处。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DeviceIntentRecorder implements InitializingBean, DisposableBean {
    /** 恢复交接的会话边界，仅用于现有有界操作审计，不是设备启停意图。 */
    private static final String SESSION = "DeviceRecovery.SESSION";
    /** 等待调度器接收启动意图的检查间隔，不在设备锁或数据库事务内等待。 */
    private static final long HANDOFF_CHECK_MS = 20;
    private final ObjectProvider<SqliteConfigService> storage;
    private final CollectionService collection;
    private final SchedulerRuntimeState scheduler;
    private final ConcurrentHashMap<String, Admission> active = new ConcurrentHashMap<>();
    private final OperationJournal.Identity session = OperationJournal.Identity.system();
    private volatile boolean unconfirmedStop;
    private boolean closing;
    private int inFlight;

    /** 在对外受理前留下未关闭标记。启用 SQLite 时无法预记不能沿用更早的正常会话。 */
    @Override public void afterPropertiesSet() {
        var store = storage.getIfAvailable();
        if (store != null) store.recordOperation(session, null, SESSION, OperationJournal.Result.ATTEMPT);
    }

    /** 只封存交接完整的会话；不改写任何设备意图。崩溃、停采漏记、关闭时仍在途均缺少正常结束证据。 */
    @Override public void destroy() {
        synchronized (this) {
            if (closing) return;
            closing = true;
            if (inFlight != 0 || unconfirmedStop) return;
        }
        try {
            var store = storage.getIfAvailable();
            if (store != null) store.recordOperation(session, null, SESSION, OperationJournal.Result.COMPLETED);
        } catch (RuntimeException unavailable) {
            log.warn("未能确认恢复交接会话结束，不补写设备意图");
        }
    }

    /** 审计按持久序号倒序；只看紧邻本次开启的完整会话，不能越过缺口向前寻找成功记录。 */
    String previousSession(SqliteConfigService store) {
        if (unconfirmedStop) return null;
        var query = new OperationJournal.Query(session.actor(), null, session.source(), SESSION, null, null, null, null);
        var events = store.operations(query).events();
        if (events.size() < 3 || !session.requestId().equals(events.get(0).requestId())
                || events.get(0).result() != OperationJournal.Result.ATTEMPT) return null;
        var end = events.get(1);
        var start = events.get(2);
        return end.result() == OperationJournal.Result.COMPLETED && start.result() == OperationJournal.Result.ATTEMPT
                && end.requestId().equals(start.requestId()) && !session.requestId().equals(end.requestId())
                ? end.requestId() : null;
    }

    record Result(boolean accepted, DeviceRuntimeSnapshot runtime, boolean recorded, StartAfterConfigSaveResult saveStart) {
        Result(boolean accepted, DeviceRuntimeSnapshot runtime, boolean recorded) {
            this(accepted, runtime, recorded, null);
        }
    }

    private record SavedStart(long revision, Supplier<StartAfterConfigSaveResult> command) { }

    /** 只跟踪正在交接的请求，不缓存任何设备状态；调度器接管后允许 STOP 直接打断连接。 */
    private static final class Admission {
        final Intent intent;
        final CountDownLatch finished = new CountDownLatch(1);
        volatile Long beforeStart;

        Admission(Intent intent) { this.intent = intent; }
    }

    private Admission enter(String id, Intent intent) {
        Admission mine = new Admission(intent);
        for (;;) {
            Admission other = active.putIfAbsent(id, mine);
            if (other == null) return mine;
            if (intent != Intent.STOP) throw new ConfigurationConflictException();
            Long before = other.beforeStart;
            if (before != null && scheduler.getIntentRevision(id) != before && active.replace(id, other, mine)) {
                return mine;
            }
            try {
                // 仅等预留交接；不能等到网络建连超时才允许手动停采。
                other.finished.await(HANDOFF_CHECK_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                unconfirmedStop = true;
                Thread.currentThread().interrupt();
                throw new IllegalStateException("启停交接中断");
            }
        }
    }

    /** 保存和受控变更共用原生命周期入口，不能把保存前的意图替换成提交后的最新值。 */
    Result startAfterSave(ConfigManager.DeviceConfigCommitResult commit, long expectedRuntimeIntent,
                          Supplier<StartAfterConfigSaveResult> command) {
        String id = commit.deviceId();
        try {
            return execute(id, Intent.START, null, expectedRuntimeIntent, null, null,
                    new SavedStart(commit.persistedRevision(), command));
        } catch (ConfigurationConflictException stale) {
            Admission owner = active.get(id);
            if ((owner != null && owner.intent == Intent.STOP)
                    || (scheduler.getIntentRevision(id) != expectedRuntimeIntent
                    && scheduler.getDesiredState(id) == SchedulerRuntimeState.DesiredState.STOPPED)) {
                return new Result(false, snapshot(id), false, new StartAfterConfigSaveResult(false, "STOP_SUPERSEDED"));
            }
            throw stale;
        }
    }

    /** 批量命令携带原始选择条件。单台命令只在取得交接权之后才读取当前意图。 */
    Result execute(String id, Intent intent, DeviceRecovery expected, long expectedRuntimeIntent,
                   StartOperation operation, BooleanSupplier command) {
        return execute(id, intent, expected, expectedRuntimeIntent, operation, command, null);
    }

    private Result execute(String id, Intent intent, DeviceRecovery expected, long expectedRuntimeIntent,
                           StartOperation operation, BooleanSupplier command, SavedStart saved) {
        synchronized (this) {
            if (closing) throw new IllegalStateException("启停交接已关闭");
            inFlight++;
        }
        Admission admission = null;
        try {
            admission = enter(id, intent);
            SqliteConfigService store = null;
            DeviceRecovery device = expected;
            long sequence = 0;
            boolean recorded = true;
            try {
                store = storage.getIfAvailable();
                if (device == null && store != null) device = store.recoveryDevice(id).orElse(null);
                if ((expected != null || saved != null) && scheduler.getIntentRevision(id) != expectedRuntimeIntent) {
                    throw new ConfigurationConflictException();
                }
                if (expected != null && (store == null || !id.equals(expected.deviceId()))) {
                    throw new ConfigurationConflictException();
                }
                if (saved != null && (store != null || saved.revision() != 0) && !matchesSave(id, saved, device)) {
                    throw new ConfigurationConflictException();
                }
                if (device != null) sequence = store.beginRecoveryIntent(device, intent);
                if (sequence <= 0 && (intent == Intent.STOP || device != null)) {
                    throw new IllegalStateException("未取得启停意图序号");
                }
            } catch (RuntimeException unavailable) {
                // 人工单台停采不能被审计库故障阻止。批量操作无权绕开逐台复核。
                if (intent != Intent.STOP || expected != null) throw unavailable;
                unconfirmedStop = true;
                recorded = false;
                log.warn("停采意图未能确认，设备={}，不得依据旧回执恢复", id);
            }
            if (expected != null || (saved != null && device != null)) {
                // 意图提交与设备操作分属两个边界；重新读取，不沿用事务前或页面上的旧状态。
                var current = store.recoveryDevice(id).orElseThrow(ConfigurationConflictException::new);
                if (current.sequence() != sequence || !id.equals(current.deviceId()) || !current.sameInstance()
                        || !current.incarnation().equals(device.incarnation()) || current.previousRevision() != device.revision()
                        || current.revision() != device.revision() || !device.source().equals(current.source())
                        || !java.util.Objects.equals(device.scope(), current.scope())
                        || !intent.name().equals(current.intent()) || !Outcome.PENDING.name().equals(current.outcome())
                        || scheduler.getIntentRevision(id) != expectedRuntimeIntent) {
                    throw new ConfigurationConflictException();
                }
            }
            if (intent == Intent.START) admission.beforeStart = scheduler.getIntentRevision(id);
            StartAfterConfigSaveResult start = saved == null ? null : saved.command().get();
            boolean accepted = saved == null ? command.getAsBoolean() : start.accepted();
            DeviceRuntimeSnapshot runtime = snapshot(id);
            if (sequence > 0) {
                try {
                    Outcome observed = outcome(intent, accepted, runtime);
                    // 单台、批量与保存后启动都只能认领本次预留，重复受理不得沿用原运行代次。
                    boolean superseded = active.get(id) != admission;
                    if (intent == Intent.START && accepted) {
                        StartOperation requested = saved == null ? operation : start.operation();
                        superseded |= (saved != null && (!"ACCEPTED".equals(start.status())
                                || device.incarnation() == null || device.incarnation().startsWith("revision:")))
                                || !ownsStart(device, requested, runtime, admission.beforeStart);
                    }
                    if (superseded) observed = Outcome.UNKNOWN;
                    recorded = store.finishRecoveryIntent(device, sequence, observed) && !superseded;
                    if (recorded && intent == Intent.START && (observed == Outcome.RUNNING
                            || observed == Outcome.READY || observed == Outcome.WAITING_FIRST_SAMPLE)) {
                        // 成功回执与本会话精确绑定。中途退出、审计缺失或被裁剪时不凭墙钟认领旧启动。
                        store.recordOperation(session, id, DeviceRecovery.START_PROOF + device.revision() + ":" + sequence,
                                OperationJournal.Result.ACCEPTED);
                    }
                } catch (RuntimeException uncertain) {
                    recorded = false;
                    log.warn("启停回执未能确认，设备={}，意图序号={}", id, sequence);
                }
            }
            return new Result(accepted, runtime, recorded, start);
        } finally {
            if (admission != null) {
                active.remove(id, admission);
                admission.finished.countDown();
            }
            synchronized (this) { inFlight--; }
        }
    }

    private static boolean matchesSave(String id, SavedStart saved, DeviceRecovery device) {
        return device != null && id.equals(device.deviceId()) && saved.revision() > 0
                && device.revision() == saved.revision() && device.incarnation() != null && !device.incarnation().isBlank()
                && ConfigManager.CONFIG_SOURCE_LOCAL.equals(device.source())
                && (device.scope() == null || ConfigManager.LOCAL_SOURCE_SCOPE.equals(device.scope()));
    }

    /** 本地版本必须核对完整绑定；远端和旧库仅有修订，不能倒推本地点位证据。 */
    private boolean ownsStart(DeviceRecovery device, StartOperation operation, DeviceRuntimeSnapshot runtime, Long before) {
        String id = device.deviceId();
        if (operation == null || runtime == null || !id.equals(operation.deviceId()) || before == null
                || scheduler.getIntentRevision(id) == before || device.incarnation() == null) return false;
        if (ConfigManager.CONFIG_SOURCE_REMOTE.equals(device.source()) || device.incarnation().startsWith("revision:")) {
            // 此类设备没有激活记录；回执仍由原修订、实例、意图序号和当前交接权联合约束。
            return device.incarnation().equals("revision:" + device.revision()) && device.revision() > 0
                    && scheduler.getDesiredState(id) == SchedulerRuntimeState.DesiredState.RUNNING;
        }
        var evidence = runtime.acquisitionEvidence();
        if (evidence == null || evidence.generation() != runtime.generation() || evidence.start() == null) return false;
        var binding = evidence.start();
        return operation.equals(binding.operation()) && binding.configVersion() == runtime.configVersion()
                && binding.persistedRevision() == device.revision() && device.incarnation().equals(binding.incarnation());
    }

    private DeviceRuntimeSnapshot snapshot(String id) {
        try {
            DeviceRuntimeSnapshot value = collection.getDeviceRuntimeSnapshot(id);
            return value != null && id.equals(value.deviceId()) ? value : null;
        } catch (RuntimeException unavailable) {
            log.warn("启停后无法核实运行状态，设备={}", id);
            return null;
        }
    }

    static Outcome outcome(Intent intent, boolean accepted, DeviceRuntimeSnapshot runtime) {
        if (!accepted) return Outcome.FAILED;
        if (runtime == null || runtime.phase() == null) return Outcome.UNKNOWN;
        if (intent == Intent.STOP) {
            return runtime.phase() == DeviceRuntimePhase.STOPPED && !runtime.running() && !runtime.starting()
                    && !runtime.connected() && !runtime.reconnecting() && "STOPPED".equals(runtime.desiredState())
                    ? Outcome.STOPPED : Outcome.UNKNOWN;
        }
        if (!"RUNNING".equals(runtime.desiredState())) return Outcome.UNKNOWN;
        if (runtime.starting()) return Outcome.STARTING;
        if (runtime.phase() == DeviceRuntimePhase.FAILED) return Outcome.FAILED;
        if (!runtime.running() || runtime.phase() == DeviceRuntimePhase.STOPPED) return Outcome.UNKNOWN;
        if (runtime.ready() && runtime.firstSampleAt() > 0 && runtime.phase() == DeviceRuntimePhase.ONLINE) {
            return Outcome.READY;
        }
        return runtime.phase() == DeviceRuntimePhase.WAITING_FIRST_SAMPLE ? Outcome.WAITING_FIRST_SAMPLE : Outcome.RUNNING;
    }
}
