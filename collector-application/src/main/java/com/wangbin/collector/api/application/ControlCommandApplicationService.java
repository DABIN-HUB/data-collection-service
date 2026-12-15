package com.wangbin.collector.api.application;

import com.wangbin.collector.api.application.DeviceControlGuard.Binding;
import com.wangbin.collector.api.application.DeviceControlGuard.Identity;
import com.wangbin.collector.api.application.DeviceControlGuard.Plan;
import com.wangbin.collector.api.application.DeviceControlGuard.Rejected;
import com.wangbin.collector.api.application.DeviceControlGuard.Target;
import com.wangbin.collector.api.controller.dto.BatchPointWriteFieldResponse;
import com.wangbin.collector.api.controller.dto.BatchPointWriteResponse;
import com.wangbin.collector.api.controller.dto.ControlOutcome;
import com.wangbin.collector.api.controller.dto.ControlPreview;
import com.wangbin.collector.api.controller.dto.ControlPreview.Action;
import com.wangbin.collector.api.controller.dto.DeviceCommandRequest;
import com.wangbin.collector.api.controller.dto.DeviceCommandResponse;
import com.wangbin.collector.api.controller.dto.PointRealtimePayload;
import com.wangbin.collector.api.controller.dto.PointWriteRequest;
import com.wangbin.collector.api.controller.dto.PointWriteResultResponse;
import com.wangbin.collector.common.constant.CommonMapKeys;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.web.result.ApiResult;
import com.wangbin.collector.common.web.result.ResultCode;
import com.wangbin.collector.core.collector.manager.CollectionManager;
import com.wangbin.collector.core.collector.scheduler.CollectionTaskGuard;
import com.wangbin.collector.core.config.persistence.OperationJournal;
import com.wangbin.collector.core.config.persistence.OperationJournal.Result;
import com.wangbin.collector.core.config.persistence.SqliteConfigService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static com.wangbin.collector.api.application.DeviceControlGuard.require;
import static com.wangbin.collector.api.controller.dto.ControlOutcome.ACKNOWLEDGED;
import static com.wangbin.collector.api.controller.dto.ControlOutcome.COMPLETED;
import static com.wangbin.collector.api.controller.dto.ControlOutcome.FAILED;
import static com.wangbin.collector.api.controller.dto.ControlOutcome.MATCHED;
import static com.wangbin.collector.api.controller.dto.ControlOutcome.MISMATCH;
import static com.wangbin.collector.api.controller.dto.ControlOutcome.PARTIAL;
import static com.wangbin.collector.api.controller.dto.ControlOutcome.READBACK_UNKNOWN;
import static com.wangbin.collector.api.controller.dto.ControlOutcome.REJECTED;
import static com.wangbin.collector.api.controller.dto.ControlOutcome.UNKNOWN;

/** 本地控制入口；预检只读缓存，执行必须消费一次性确认。重启后旧票据全部失效。 */
@Service
@RequiredArgsConstructor
public class ControlCommandApplicationService {
    /** 人工确认时限，不是协议超时。 */
    private static final Duration LIFETIME = Duration.ofSeconds(45);
    /** 单进程最多保留的未执行确认数量。 */
    private static final int MAX_PENDING = 256;
    /** 统一拒绝文案，不回显令牌、原始报文或底层异常。 */
    private static final String INVALID = "确认已失效或目标发生变化，请重新核对";

    /** 仅记录业务操作号和固定分类，不输出异常、点位值及票据。 */
    private static final System.Logger LOG = System.getLogger(ControlCommandApplicationService.class.getName());
    /** 诊断回执的站号字段，与请求中的从站参数不同。 */
    private static final String DIAGNOSTIC_UNIT = "unitId";

    private final ObjectProvider<SqliteConfigService> controlAudit;
    private final DeviceControlGuard guard;
    private final CollectionManager manager;
    private final CollectionTaskGuard generations;
    private final RealtimeDataQueryApplicationService realtime;
    private final Map<String, Ticket> pending = new HashMap<>();
    private final Set<String> executing = new HashSet<>();
    private final Map<PreviewOwner, String> preparing = new HashMap<>();

    private record PreviewOwner(String actorId, String deviceId) { }

    /** 预检与实际执行由不同路由决定，不读取请求体中的执行标志。 */
    public enum Stage { PREVIEW, EXECUTE }

    /** 此对象由控制器从已认证请求构造，绝不作为请求体接收。 */
    public record Caller(String actorId, Set<String> scopes) { }

    private record Ticket(String operationId, Binding binding, long issuedAt) {
        boolean expired() { return System.nanoTime() - issuedAt >= LIFETIME.toNanos(); }
    }

    /** 只接受独立的单点值，禁止按别名解析。 */
    public ApiResult<?> writePoint(Caller caller, String id, String pointId, PointWriteRequest request, Stage stage) {
        if (request == null || pointId == null || request.getValue() == null
                || request.getValues() == null || !request.getValues().isEmpty()) return reject("请仅提交单点写入值");
        return control(caller, id, Action.SINGLE, null, Map.of(pointId, request.getValue()), request.getConfirmation(), stage);
    }

    /** 预检整批通过后才允许提交，执行结果按原始点位顺序逐项返回。 */
    public ApiResult<?> writePoints(Caller caller, String id, PointWriteRequest request, Stage stage) {
        if (request == null || request.getValue() != null || request.getValues() == null) return reject("请仅提交点位值映射");
        return control(caller, id, Action.BATCH, null, request.getValues(), request.getConfirmation(), stage);
    }

    /** 禁止透传地址、站号、原始帧或自由参数。 */
    public ApiResult<?> executeCommand(Caller caller, String id, DeviceCommandRequest request, Stage stage) {
        if (request == null || request.getParams() == null || !request.getParams().isEmpty()) return reject("命令不允许自定义参数");
        return control(caller, id, Action.COMMAND, request.getCommand(), Map.of(), request.getConfirmation(), stage);
    }

    private ApiResult<?> control(Caller caller, String id, Action action, String command, Map<String, Object> values,
                                 String confirmation, Stage stage) {
        boolean claimed = false;
        try {
            Identity actor = identity(caller);
            if (stage == Stage.PREVIEW) {
                require(confirmation == null, "预检不得携带旧确认");
                PreviewOwner owner = new PreviewOwner(actor.actorId(), id);
                String operationId = OperationJournal.Context.current().requestId();
                beginPreview(owner, operationId);
                try {
                    return preview(guard.resolve(actor, id, action, command, values), owner, operationId);
                } finally {
                    endPreview(owner, operationId);
                }
            }
            require(stage == Stage.EXECUTE, INVALID);
            Ticket ticket = claim(confirmation, actor, id);
            // 同票可能已由另一个请求消费。本次没有派发，不代表原操作未下发。
            if (ticket == null) {
                ApiResult<?> invalid = reject("确认无效或已使用，本次未重发，原操作结果请另行核实");
                invalid.setMachineCode("CONTROL_CONFIRMATION_INVALID");
                return invalid;
            }
            claimed = true;
            Plan plan = guard.resolve(actor, id, action, command, values);
            require(ticket.binding().equals(plan.binding()) && guard.current(plan) && !ticket.expired(), INVALID);
            return auditedDispatch(plan, ticket);
        } catch (Rejected denied) {
            return reject(denied.getMessage());
        } catch (RuntimeException unavailable) {
            return reject("无法核实控制条件，请重新核对设备、权限及配置");
        } finally {
            if (claimed) release(id);
        }
    }

    /** 面板在确认期间与提交前核对原票，不签发新票、不访问协议，也不延长有效期。 */
    public ApiResult<?> check(Caller caller, String id, String confirmation) {
        try {
            Identity actor = identity(caller);
            Ticket ticket = lookup(confirmation, actor, id);
            Binding binding = ticket.binding();
            Map<String, Object> values = new LinkedHashMap<>();
            binding.targets().forEach(target -> values.put(target.id(), target.value()));
            Plan plan = guard.resolve(actor, id, binding.action(), binding.command(), values);
            require(binding.equals(plan.binding()) && guard.current(plan)
                    && ticket == lookup(confirmation, actor, id), INVALID);
            return ApiResult.success(ticket.operationId());
        } catch (RuntimeException unavailable) {
            invalidate(confirmation, id, caller);
            return reject(INVALID);
        }
    }

    /** 仅撤销当前主体、本设备的未消费票据；不得取消已派发的操作。 */
    public ApiResult<?> cancel(Caller caller, String id, String confirmation) {
        try {
            identity(caller);
            invalidate(confirmation, id, caller);
            ApiResult<?> result = ApiResult.success();
            result.setMachineCode("CONTROL_CANCEL");
            return result;
        } catch (Rejected denied) {
            return reject(denied.getMessage());
        }
    }

    private Identity identity(Caller caller) {
        require(caller != null && caller.actorId() != null && caller.scopes() != null, "身份不可用");
        OperationJournal.Identity audit = OperationJournal.Context.current();
        require(audit.actor().equals(caller.actorId()) && ("OPS_TOKEN".equals(audit.source()) || "SERVICE".equals(audit.source()))
                && caller.scopes().contains("DEVICE_WRITE"), "设备写入授权或请求审计身份不可用");
        return new Identity(caller.actorId(), Set.copyOf(caller.scopes()));
    }

    private ApiResult<ControlPreview> preview(Plan plan, PreviewOwner owner, String operationId) {
        Binding b = plan.binding();
        List<ControlPreview.Point> rows = b.targets().stream().map(t -> observe(b, t)).toList();
        require(guard.current(plan), INVALID);
        String key = UUID.randomUUID().toString();
        Ticket ticket = issue(key, b, owner, operationId);
        return ApiResult.success(new ControlPreview(ticket.operationId(), key, LIFETIME.toMillis(), b.actor().actorId(),
                b.deviceId(), b.protocol(), b.action(), b.revision(), b.command(), b.unitId(), rows));
    }

    private ControlPreview.Point observe(Binding binding, Target target) {
        // 单独的写入授权不等于遥测读取授权；只写点位也不提供缓存读值。
        if (!binding.actor().scopes().contains("VIEW") || !target.readback()) {
            return new ControlPreview.Point(target.id(), target.address(), target.unitId(), target.type(),
                    target.value(), false, null, "未开放读取", true, null);
        }
        String id = binding.deviceId();
        var response = realtime.getPointData(id, target.id());
        PointRealtimePayload data = response != null && "success".equals(response.getStatus())
                && id.equals(response.getDeviceId()) && target.id().equals(response.getPointId()) ? response.getData() : null;
        boolean present = data != null && id.equals(data.getDeviceId()) && target.id().equals(data.getPointId())
                && target.type().equals(data.getDataType()) && target.address().equals(data.getAddress())
                && (data.getUnitId() == null || data.getUnitId() == target.unitId())
                && Boolean.TRUE.equals(data.getHasCachedValue()) && scalar(data.getValue());
        Long sample = present ? data.getLastSuccessfulCollectionAt() : null;
        boolean stale = !present || sample == null || sample <= 0 || !Boolean.FALSE.equals(data.getStale())
                || !Boolean.TRUE.equals(data.getProcessSuccess()) || !Boolean.FALSE.equals(data.getSkipped())
                || !Boolean.TRUE.equals(data.getQualityAvailable()) || !Boolean.TRUE.equals(data.getQualityAcceptable());
        String quality = !present ? "无有效观测" : !Boolean.TRUE.equals(data.getQualityAvailable()) ? "质量未知"
                : Objects.toString(data.getQualityDescription(), "质量未知");
        return new ControlPreview.Point(target.id(), target.address(), target.unitId(), target.type(), target.value(),
                target.readback(), present ? data.getValue() : null, quality, stale, sample);
    }

    private boolean scalar(Object value) {
        return value instanceof Boolean || value instanceof Number number && Double.isFinite(number.doubleValue());
    }

    /** 在观测前占位，防止旧预览晚于新预览、甚至晚于同设备的执行结束才签出票据。 */
    private synchronized void beginPreview(PreviewOwner owner, String operationId) {
        require(!executing.contains(owner.deviceId()), "设备已有控制请求执行中");
        require(preparing.size() < MAX_PENDING || preparing.containsKey(owner), "待预检操作过多");
        preparing.put(owner, operationId);
        pending.values().removeIf(t -> t.expired() || (t.binding().deviceId().equals(owner.deviceId())
                && t.binding().actor().actorId().equals(owner.actorId())));
    }

    private synchronized void endPreview(PreviewOwner owner, String operationId) {
        preparing.remove(owner, operationId);
    }

    private synchronized Ticket issue(String key, Binding binding, PreviewOwner owner, String operationId) {
        require(operationId.equals(preparing.get(owner)) && !executing.contains(binding.deviceId()), INVALID);
        require(pending.size() < MAX_PENDING, "待确认操作过多，请稍后重新核对");
        Ticket ticket = new Ticket(operationId, binding, System.nanoTime());
        pending.put(key, ticket);
        return ticket;
    }

    private synchronized Ticket lookup(String key, Identity actor, String id) {
        Ticket ticket = pending.get(key);
        require(ticket != null && !ticket.expired() && ticket.binding().actor().equals(actor)
                && ticket.binding().deviceId().equals(id), INVALID);
        return ticket;
    }

    private synchronized void invalidate(String key, String id, Caller caller) {
        Ticket ticket = pending.get(key);
        if (ticket != null && caller != null && ticket.binding().actor().actorId().equals(caller.actorId())
                && ticket.binding().deviceId().equals(id)) pending.remove(key);
    }

    private synchronized Ticket claim(String key, Identity actor, String id) {
        Ticket ticket = pending.get(key);
        if (ticket == null || !ticket.binding().actor().actorId().equals(actor.actorId())) return null;
        pending.remove(key);
        if (ticket.expired() || !ticket.binding().actor().equals(actor) || !ticket.binding().deviceId().equals(id)) return null;
        require(executing.add(id), "设备已有控制请求执行中");
        // 其他操作者可能基于写前观测确认；先撤销同一设备的其余旧预览。
        preparing.keySet().removeIf(owner -> id.equals(owner.deviceId()));
        pending.values().removeIf(t -> id.equals(t.binding().deviceId()));
        return ticket;
    }

    private synchronized void release(String id) {
        executing.remove(id);
    }

    /** 只有关联信息的异常回执，不能伪造已下发的点位清单。 */
    public record Unconfirmed(String operationId, String deviceId, ControlOutcome outcome) { }

    /** 请求审计按各自请求号记录；业务审计按预览操作号串联派发与最终回执。 */
    private ApiResult<?> auditedDispatch(Plan plan, Ticket ticket) {
        Binding binding = plan.binding();
        OperationJournal.Identity request = OperationJournal.Context.current();
        OperationJournal.Identity audit = new OperationJournal.Identity(ticket.operationId(), request.actor(), request.source());
        String action = "CONTROL." + binding.action().name();
        SqliteConfigService journal;
        try {
            journal = controlAudit.getObject();
            journal.recordOperation(audit, binding.deviceId(), action, Result.ATTEMPT);
        } catch (RuntimeException unavailable) {
            return reject("控制审计不可用，本次未下发");
        }
        ApiResult<?> response = dispatch(plan, ticket);
        try {
            Result result = switch (response.getMachineCode()) {
                case "CONTROL_COMPLETED" -> Result.COMPLETED;
                case "CONTROL_ACKNOWLEDGED", "CONTROL_MATCHED" -> Result.ACCEPTED;
                case "CONTROL_REJECTED" -> Result.REJECTED;
                case "CONTROL_FAILED", "CONTROL_MISMATCH" -> Result.FAILED;
                default -> Result.UNKNOWN;
            };
            journal.recordOperation(audit, binding.deviceId(), action + "." + response.getMachineCode(), result);
        } catch (RuntimeException unavailable) {
            // 已派发，后置审计故障不能改写回执，更不能触发补发。
            LOG.log(System.Logger.Level.WARNING, "设备控制结果审计未确认，操作号：{0}", ticket.operationId());
        }
        return response;
    }

    private ApiResult<?> dispatch(Plan plan, Ticket ticket) {
        try {
            return switch (plan.binding().action()) {
                case SINGLE -> single(plan, ticket);
                case BATCH -> batch(plan, ticket);
                case COMMAND -> command(plan, ticket);
            };
        } catch (RuntimeException uncertain) {
            // 进入派发阶段后不再把异常解释为“未发送”。
            return receipt(UNKNOWN, new Unconfirmed(ticket.operationId(), plan.binding().deviceId(), UNKNOWN));
        }
    }

    private ApiResult<?> single(Plan plan, Ticket ticket) {
        long start = System.currentTimeMillis();
        Target target = plan.binding().targets().get(0);
        DataPoint point = plan.points().get(target.id());
        BatchPointWriteFieldResponse field = writeOnce(plan, ticket, target);
        ControlOutcome outcome = field.getOutcome();
        boolean read = outcome == MATCHED || outcome == MISMATCH;
        PointWriteResultResponse data = PointWriteResultResponse.builder()
                .operationId(ticket.operationId()).deviceId(plan.binding().deviceId()).pointId(target.id())
                .pointCode(point.getPointCode()).pointName(point.getPointName()).value(target.value()).requestedValue(target.value())
                .outcome(outcome).accepted(outcome != REJECTED).success(field.getSuccess()).error(field.getError())
                .writeSuccess(outcome == UNKNOWN ? null : Boolean.valueOf(read || outcome == READBACK_UNKNOWN || outcome == ACKNOWLEDGED))
                .readbackAttempted(field.getReadbackAttempted()).readbackSuccess(read ? outcome == MATCHED : null).readbackValue(field.getReadbackValue())
                .startedAt(start).completedAt(System.currentTimeMillis()).message(message(outcome)).build();
        return receipt(outcome, data);
    }

    private ApiResult<?> batch(Plan plan, Ticket ticket) {
        Map<String, BatchPointWriteFieldResponse> fields = new LinkedHashMap<>();
        boolean stopped = false;
        for (Target target : plan.binding().targets()) {
            BatchPointWriteFieldResponse row = stopped ? field(plan, target, REJECTED, null) : writeOnce(plan, ticket, target);
            fields.put(target.id(), row);
            // 不使用可能回退重发的协议批写；未知、回核异常或目标失效后不再发送其余项。
            stopped = row.getOutcome() != MATCHED && row.getOutcome() != ACKNOWLEDGED && row.getOutcome() != FAILED;
        }
        long successful = fields.values().stream().filter(row -> Boolean.TRUE.equals(row.getSuccess())).count();
        var outcomes = fields.values().stream().map(BatchPointWriteFieldResponse::getOutcome).distinct().toList();
        ControlOutcome outcome = outcomes.contains(UNKNOWN) ? UNKNOWN
                : outcomes.contains(READBACK_UNKNOWN) ? READBACK_UNKNOWN
                : outcomes.size() == 1 ? outcomes.get(0) : successful == fields.size() ? ACKNOWLEDGED : PARTIAL;
        return receipt(outcome, BatchPointWriteResponse.builder().operationId(ticket.operationId()).outcome(outcome)
                .deviceId(plan.binding().deviceId()).fields(fields).total(fields.size()).mapped((long) fields.size())
                .success(successful).build());
    }

    private BatchPointWriteFieldResponse writeOnce(Plan plan, Ticket ticket, Target target) {
        String id = plan.binding().deviceId();
        DataPoint point = plan.points().get(target.id());
        boolean sent = false;
        try {
            if (!guard.current(plan) || ticket.expired()) return field(plan, target, REJECTED, null);
            sent = true;
            boolean ack = generations.callWithContext(id, plan.generation(), () -> manager.writePoint(id, point, target.value()));
            if (!ack) return field(plan, target, FAILED, null);
        } catch (Exception error) {
            return field(plan, target, sent ? UNKNOWN : REJECTED, null);
        }
        if (!target.readback() || !plan.binding().actor().scopes().contains("VIEW")) {
            return field(plan, target, ACKNOWLEDGED, null);
        }
        boolean attempted = false;
        try {
            if (!guard.current(plan)) return field(plan, target, READBACK_UNKNOWN, null, false);
            attempted = true;
            Object actual = generations.callWithContext(id, plan.generation(), () -> manager.readPoint(id, point));
            if (!scalar(actual) || !guard.current(plan)) return field(plan, target, READBACK_UNKNOWN, null, true);
            return field(plan, target, agrees(target, actual) ? MATCHED : MISMATCH, actual, true);
        } catch (Exception unavailable) {
            return field(plan, target, READBACK_UNKNOWN, null, attempted);
        }
    }

    private boolean agrees(Target target, Object actual) {
        if (target.value() instanceof Boolean flag) {
            return flag.equals(actual) || actual instanceof Number n && n.doubleValue() == (flag ? 1.0 : 0.0);
        }
        if (!(actual instanceof Number read)) return false;
        Number expected = (Number) target.value();
        return switch (target.type()) {
            case "FLOAT", "FLOAT32" -> expected.floatValue() == read.floatValue();
            default -> expected.doubleValue() == read.doubleValue();
        };
    }

    private BatchPointWriteFieldResponse field(Plan plan, Target target, ControlOutcome outcome, Object actual) {
        return field(plan, target, outcome, actual, false);
    }

    private BatchPointWriteFieldResponse field(Plan plan, Target target, ControlOutcome outcome, Object actual, boolean attempted) {
        boolean success = outcome == MATCHED || outcome == ACKNOWLEDGED;
        return BatchPointWriteFieldResponse.builder().pointId(target.id()).pointCode(plan.points().get(target.id()).getPointCode())
                .mapped(true).value(target.value()).readbackAttempted(attempted).readbackValue(actual).outcome(outcome).success(success)
                .error(success ? null : message(outcome)).build();
    }

    private ApiResult<?> command(Plan plan, Ticket ticket) {
        Binding b = plan.binding();
        Map<String, Object> params = Map.of(DeviceControlGuard.SLAVE_ID, b.unitId());
        ControlOutcome outcome = diagnosticOutcome(plan, ticket, params);
        return receipt(outcome, DeviceCommandResponse.builder().operationId(ticket.operationId()).outcome(outcome)
                .deviceId(b.deviceId()).command(b.command()).params(params).result(message(outcome)).build());
    }

    private ControlOutcome diagnosticOutcome(Plan plan, Ticket ticket, Map<String, Object> params) {
        Binding b = plan.binding();
        boolean dispatched = false;
        try {
            if (!guard.current(plan) || ticket.expired()) return REJECTED;
            dispatched = true;
            Object result = generations.callWithContext(b.deviceId(), plan.generation(),
                    () -> manager.executeCommand(b.deviceId(), b.command(), params));
            if (result instanceof Map<?, ?> data && b.unitId().equals(data.get(DIAGNOSTIC_UNIT))
                    && !data.containsKey(CommonMapKeys.ERROR) && guard.current(plan)) {
                Object connected = data.get(CommonMapKeys.DEVICE_CONNECTED);
                if (Boolean.TRUE.equals(connected) && "SUCCESS".equals(data.get(CommonMapKeys.CONNECTION_TEST))) return COMPLETED;
                // 驱动也把超时包装为 FAILED + error，不能由此推断设备明确拒绝。
                if (Boolean.FALSE.equals(connected) && "FAILED".equals(data.get(CommonMapKeys.CONNECTION_TEST))) return FAILED;
            }
            return UNKNOWN;
        } catch (Exception uncertain) {
            return dispatched ? UNKNOWN : REJECTED;
        }
    }

    private static <T> ApiResult<T> receipt(ControlOutcome outcome, T data) {
        boolean ok = outcome == COMPLETED || outcome == ACKNOWLEDGED || outcome == MATCHED;
        ApiResult<T> response = ok ? ApiResult.success(message(outcome), data)
                : ApiResult.error(ResultCode.OPERATION_FAILED.getCode(), message(outcome));
        response.setData(data);
        response.setMachineCode("CONTROL_" + outcome.name());
        return response;
    }

    private static ApiResult<?> reject(String reason) {
        ApiResult<?> result = ApiResult.error(ResultCode.DATA_INVALID.getCode(), reason);
        result.setMachineCode("CONTROL_REJECTED");
        return result;
    }

    private static String message(ControlOutcome outcome) {
        return switch (outcome) {
            case REJECTED -> "未下发，确认失效或前序操作未核实";
            case FAILED -> "协议明确返回失败";
            case UNKNOWN -> "设备结果未知，请先核实现场，禁止直接重发";
            case ACKNOWLEDGED -> "仅收到协议回执，未验证动作生效";
            case MATCHED -> "本次读回值一致，不代表现场动作已生效";
            case MISMATCH -> "收到协议回执，但读回值不一致";
            case READBACK_UNKNOWN -> "收到协议回执，无法核实读回值";
            case PARTIAL -> "批量操作结果不同，请逐项核实";
            case COMPLETED -> "连接诊断已返回正常";
        };
    }
}
