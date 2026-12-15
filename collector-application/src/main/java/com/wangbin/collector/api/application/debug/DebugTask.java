package com.wangbin.collector.api.application.debug;

import com.wangbin.collector.api.application.debug.DeviceDebug.*;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.core.collector.converter.CollectorValueConverter;
import com.wangbin.collector.core.debug.DebugProtocol;
import com.wangbin.collector.core.debug.DebugProtocol.*;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

/** 一份冻结草稿对应一个任务。状态锁只保护认领、结果和定时器，不跨驱动调用。 */
final class DebugTask {
    /** 结束后保留结果的秒数；同目标任务之间至少间隔一秒。 */
    private static final long RETENTION_SECONDS = 60;
    /** 整批到期后只允许该时长的驱动清理宽限；超过时保持隔离，不能冒充断开成功。 */
    private static final long CLOSE_GRACE_NANOS = TimeUnit.SECONDS.toNanos(3);
    private final Ticket ticket;
    private final Request request;
    private final DebugProtocol protocol;
    private final Target target;
    private final Map<String, DataPoint> valid;
    private final Map<String, BrowsePoint> readable;
    private final CollectorValueConverter converter = new CollectorValueConverter();
    private final Map<String, Row> rows = new LinkedHashMap<>();
    private final long started = System.nanoTime();
    private List<String> nodes = List.of();
    private Stage evidence;
    private Cleanup cleanup = Cleanup.NOT_OPENED;
    private State state = State.QUEUED;
    private String message = "等待调试执行器";
    private ScheduledFuture<?> watchdog;
    private ScheduledFuture<?> cleanupWatchdog;
    private boolean quarantined;
    private Thread owner;
    private boolean cancelled;
    private boolean expired;
    private long finished;

    DebugTask(Ticket ticket, Request request, DebugProtocol protocol, Target target,
              Map<String, DataPoint> valid, Map<String, BrowsePoint> readable) {
        this.ticket = ticket;
        this.request = request;
        this.protocol = protocol;
        this.target = target;
        this.valid = valid;
        this.readable = readable;
        for (Point p : request.points()) {
            rows.put(p.pointId(), valid.containsKey(p.pointId()) ? empty(p.pointId(), Status.PENDING, "等待执行")
                    : empty(p.pointId(), Status.UNEVALUATED, "地址、类型、站号、数值转换或选项不支持，请核对点位。"));
        }
    }

    void start(ExecutorService workers, ScheduledExecutorService clock) {
        Thread caller = Thread.currentThread();
        try {
            synchronized (this) {
                watchdog = clock.schedule(this::expire, target.deadline() - System.nanoTime(), TimeUnit.NANOSECONDS);
                cleanupWatchdog = clock.schedule(this::quarantine,
                        target.deadline() - System.nanoTime() + CLOSE_GRACE_NANOS, TimeUnit.NANOSECONDS);
                clock.schedule(this::forget, RETENTION_SECONDS + 20, TimeUnit.SECONDS);
            }
            workers.execute(() -> {
                // 共享执行器采用调用者回退策略，饱和时拒绝把协议通信转到请求线程。
                if (Thread.currentThread() == caller) reject();
                else run();
            });
        } catch (RejectedExecutionException busy) {
            reject();
        }
    }

    private synchronized void reject() {
        if (finished == 0) finish("执行器繁忙，未发起通信。");
    }

    synchronized boolean matches(Ticket candidate) {
        return ticket.equals(candidate) && System.nanoTime() - target.deadline() < TimeUnit.SECONDS.toNanos(RETENTION_SECONDS);
    }

    synchronized boolean available() {
        return finished != 0 && cleanup != Cleanup.UNCONFIRMED && System.nanoTime() - finished >= TimeUnit.SECONDS.toNanos(1);
    }

    synchronized Snapshot snapshot() {
        int completed = (int) rows.values().stream().filter(row -> row.status() != Status.PENDING).count();
        List<String> visible = state == State.COMPLETE && request.action() == Action.BROWSE
                && cleanup == Cleanup.CLOSE_RETURNED ? nodes : List.of();
        return new Snapshot(ticket, request.action(), state, evidence, message, completed, rows.size(),
                TimeUnit.NANOSECONDS.toMillis((finished == 0 ? System.nanoTime() : finished) - started),
                cleanup, List.copyOf(rows.values()), visible, visible.stream().map(readable::get).toList());
    }

    synchronized void cancel() {
        if (finished != 0 || expired) return;
        cancelled = true;
        message = "已请求取消；在途操作结束后清理，不再开始下一项。";
        if (owner == null) finish(null);
    }

    synchronized void expire() {
        if (finished != 0) return;
        expired = true;
        if (owner == null) finish(null);
        else {
            message = "已到整批期限，等待驱动退出和清理；目标仍被占用。";
            if (state != State.CLOSING) owner.interrupt();
        }
    }

    /** 不能并发关闭在途驱动或复用未退出的任务。只中断仍由本任务持有的线程，不在计时器上做网络操作。 */
    private synchronized void quarantine() {
        if (finished != 0) return;
        expired = true;
        if (owner == null) {
            finish(null);
            return;
        }
        quarantined = true;
        cleanup = Cleanup.UNCONFIRMED;
        state = State.TIMEOUT;
        message = "驱动未在期限内退出，连接释放未确认。已隔离该任务，请由管理员核查。";
        rows.replaceAll((id, row) -> row.status() == Status.PENDING
                ? empty(id, Status.TIMEOUT, "超过调试期限，未确认结果。") : row);
        owner.interrupt();
    }

    private synchronized void forget() {
        rows.clear();
        nodes = List.of();
    }

    private synchronized boolean claim() {
        if (finished != 0 || owner != null) return false;
        if (request.action() == Action.READ && valid.isEmpty()) {
            finish("所选点均未通过校验，未连接设备。");
            return false;
        }
        owner = Thread.currentThread();
        state = State.CONNECTING;
        message = "正在建立独立连接";
        cleanup = Cleanup.PENDING;
        return true;
    }

    private void run() {
        if (!claim()) return;
        String failure = null;
        Session session = null;
        try {
            target.remaining(3000);
            session = protocol.session(target);
            Stage connected = session.connect();
            synchronized (this) {
                target.remaining(3000);
                evidence = connected;
                if (cancelled) return;
                state = State.READING;
                message = "独立连接已建立，正核对响应";
            }
            if (request.action() == Action.BROWSE) {
                List<String> observed = session.browse(request.browseRoot());
                synchronized (this) {
                    target.remaining(3000);
                    nodes = observed.stream().filter(readable::containsKey).distinct().limit(16).toList();
                }
            } else if (request.action() == Action.READ) {
                read(session);
            }
        } catch (Exception caught) {
            Exception error = classify(caught);
            failure = reason(error);
            if (timeout(error)) synchronized (this) { expired = true; }
        } finally {
            synchronized (this) {
                if (!quarantined) state = State.CLOSING;
                // 在状态锁内清除通信超时中断；此后清理看门狗发出的中断不能被误清。
                Thread.interrupted();
            }
            boolean closed = false;
            try {
                if (session != null) session.close();
                closed = true;
            } catch (Exception error) {
                failure = "不能确认独立连接已关闭，已禁止新任务，请由管理员核查。";
            } finally {
                synchronized (this) {
                    if (quarantined) {
                        // 关闭方法可能吞掉中断后返回，不能以此判定连接已释放或重新开放准入。
                        failure = message;
                    } else {
                        cleanup = !closed ? Cleanup.UNCONFIRMED
                                : session == null ? Cleanup.NOT_OPENED : Cleanup.CLOSE_RETURNED;
                    }
                    finish(failure);
                }
            }
        }
    }

    /** 单点为最小协议批，不跨站、跨区合并，也不读取点表空洞。 */
    private void read(Session session) throws Exception {
        boolean first = true;
        for (Point input : request.points()) {
            DataPoint point = valid.get(input.pointId());
            if (point == null) continue;
            if (!first) TimeUnit.MILLISECONDS.sleep(200);
            first = false;
            synchronized (this) {
                if (cancelled || expired) return;
                target.remaining(3000);
            }
            long start = System.nanoTime();
            Row row;
            try {
                Sample sample = session.read(point);
                target.remaining(3000);
                row = project(point, sample, elapsed(start));
                synchronized (this) { evidence = Stage.READ_RESPONSE; }
            } catch (Exception caught) {
                Exception error = classify(caught);
                boolean late = timeout(error);
                String detail = reason(error);
                row = new Row(input.pointId(), late ? Status.TIMEOUT : Status.READ_FAILED, detail,
                        null, null, null, null, null, null, elapsed(start));
                synchronized (this) {
                    if (expired) return;
                    rows.put(input.pointId(), row);
                    if (error instanceof Failure f && f.reason() == Reason.NO_EVENT && evidence != Stage.READ_RESPONSE) {
                        evidence = Stage.SUBSCRIBED;
                    }
                }
                if (late || error instanceof java.io.IOException || error instanceof ExecutionException
                        || error instanceof Failure f && (f.reason() == Reason.AUTH || f.reason() == Reason.BUSY || f.reason() == Reason.SECURITY)) throw error;
                continue;
            }
            synchronized (this) {
                if (expired) return;
                rows.put(input.pointId(), row);
            }
        }
    }

    private Row project(DataPoint point, Sample sample, long elapsed) {
        Object value = sample.raw();
        String raw = null;
        String engineering = null;
        Status status = Status.UNEVALUATED;
        String reason = "响应值为空，未转换。";
        if (value != null) {
            try {
                raw = scalar(value);
                if (sample.quality() == Quality.BAD || sample.quality() == Quality.UNCERTAIN) {
                    reason = "协议质量非正常，未计算工程值。";
                } else {
                    engineering = scalar(converter.convertData(point, value));
                    status = Status.SUCCESS;
                    reason = sample.quality() == Quality.UNKNOWN ? "已读取；协议未提供质量。" : "已读取";
                }
            } catch (RuntimeException invalid) {
                status = Status.CONVERSION_FAILED;
                reason = "只允许有限数值或布尔标量，请核对类型及缩放。";
            }
        }
        return new Row(point.getPointId(), status, reason, raw, engineering, sample.quality(), sample.source(),
                sample.receivedAt(), sample.sourceAt(), elapsed);
    }

    private static String scalar(Object value) {
        if (value instanceof Boolean flag) return flag.toString();
        if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue())) throw new IllegalArgumentException();
        String text = number.toString();
        if (text.length() > 64) throw new IllegalArgumentException();
        return text;
    }

    private void finish(String failure) {
        if (watchdog != null) watchdog.cancel(false);
        if (cleanupWatchdog != null) cleanupWatchdog.cancel(false);
        owner = null;
        finished = System.nanoTime();
        expired |= finished - target.deadline() >= 0;
        Status rest = expired ? Status.TIMEOUT : cancelled ? Status.CANCELLED : Status.NOT_EXECUTED;
        String detail = expired ? "超时，未继续执行。" : cancelled ? "已取消，未开始。" : "连接或会话失败，未执行。";
        rows.replaceAll((id, row) -> row.status() == Status.PENDING ? empty(id, rest, detail) : row);
        long ok = rows.values().stream().filter(row -> row.status() == Status.SUCCESS).count();
        if (cleanup == Cleanup.UNCONFIRMED) {
            state = expired ? State.TIMEOUT : State.FAILED;
            message = failure;
        } else if (expired || cancelled) {
            state = expired ? State.TIMEOUT : State.CANCELLED;
            message = expired ? "任务超时，请检查目标可用性或缩小批次。" : "已取消；保留已完成的点位结果。";
        } else if (failure != null || evidence == null || (!rows.isEmpty() && ok == 0)) {
            state = ok > 0 ? State.PARTIAL : State.FAILED;
            message = failure != null ? failure : "未得到可用结果，请逐行核对原因。";
        } else {
            state = ok == rows.size() ? State.COMPLETE : State.PARTIAL;
            message = evidence == Stage.TRANSPORT_ONLY ? "仅确认传输连接，请试读指定点位核对协议响应。"
                    : rows.isEmpty() ? "通信检查结束，请核对实际证据。" : "可用结果 " + ok + " / " + rows.size();
        }
    }

    private static Row empty(String id, Status status, String reason) {
        return new Row(id, status, reason, null, null, null, null, null, null, 0);
    }

    private static long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private Exception classify(Exception error) {
        Throwable cause = error;
        for (int i = 0; i < 6 && cause != null; i++, cause = cause.getCause()) {
            if (cause instanceof Failure known) return known;
            var mapped = protocol.driverReason(cause);
            if (mapped.isPresent()) return new Failure(mapped.get());
        }
        return error;
    }

    private static boolean timeout(Throwable error) {
        for (int i = 0; i < 6 && error != null; i++, error = error.getCause()) {
            if (error instanceof Failure failure && failure.reason() == Reason.TIMEOUT) return true;
            if (error instanceof TimeoutException || error instanceof InterruptedException
                    || error instanceof SocketTimeoutException || error instanceof java.net.http.HttpTimeoutException) return true;
        }
        return false;
    }

    private static String reason(Exception error) {
        if (timeout(error)) return "响应超时，请核对设备负载和网络。";
        Throwable underlying = error;
        for (int i = 0; i < 6 && underlying != null; i++, underlying = underlying.getCause()) {
            if (underlying instanceof ConnectException) return "传输连接被拒绝，请核查端口与监听状态。";
            if (underlying instanceof javax.net.ssl.SSLException) return "安全握手失败，请核对证书和信任链。";
            if (underlying instanceof Failure) break;
        }
        if (underlying instanceof Failure failure) return switch (failure.reason()) {
            case AUTH -> "认证或访问被拒绝；不使用生产凭据。";
            case SECURITY -> "安全握手失败，请核查端点安全策略和信任关系。";
            case TIMEOUT -> "目标响应超时，请检查网络和设备负载。";
            case BUSY -> "目标忙，请稍后再检查。";
            case ADDRESS -> "地址读取失败，请核对地址和数据类型。";
            case MISSING_FIELD -> "响应中不存在指定字段。";
            case NO_EVENT -> "订阅已确认，观察窗口内未收到消息。";
            case TOO_LARGE -> "响应超过预览上限。";
            case UNSUPPORTED -> "该操作或标量类型不受支持。";
            case PROTOCOL -> "协议响应不符合预期，请核对协议和设备参数。";
        };
        return "连接或协议交换失败，请核查目标、认证模式及设备状态。";
    }
}
