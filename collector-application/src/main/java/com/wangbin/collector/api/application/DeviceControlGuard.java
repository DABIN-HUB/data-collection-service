package com.wangbin.collector.api.application;

import com.wangbin.collector.api.controller.dto.ControlPreview.Action;
import com.wangbin.collector.api.controller.dto.ControlPreview.Revision;
import com.wangbin.collector.common.constant.ProtocolConstant;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.domain.entity.DeviceConnection;
import com.wangbin.collector.core.collector.CollectionService;
import com.wangbin.collector.core.collector.manager.CollectionManager;
import com.wangbin.collector.core.collector.protocol.base.CommandableCollector;
import com.wangbin.collector.core.collector.protocol.base.ProtocolCollector;
import com.wangbin.collector.core.collector.protocol.base.ReadableCollector;
import com.wangbin.collector.core.collector.protocol.base.WritableCollector;
import com.wangbin.collector.core.collector.runtime.DeviceRuntimePhase;
import com.wangbin.collector.core.collector.runtime.DeviceRuntimeSnapshot;
import com.wangbin.collector.core.collector.scheduler.CollectionTaskGuard;
import com.wangbin.collector.core.config.manager.ConfigManager;
import com.wangbin.collector.core.config.model.DeviceContext;
import com.wangbin.collector.core.config.protocol.PointAddressPlanner;
import com.wangbin.collector.core.config.protocol.ProtocolCapabilityState;
import com.wangbin.collector.core.config.protocol.ProtocolDescriptor;
import com.wangbin.collector.core.config.protocol.ProtocolDescriptorRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 只校验已有控制能力。站点授权、持久配置、当前运行上下文、协议声明缺一不可。 */
@Component
@RequiredArgsConstructor
class DeviceControlGuard {
    /** 单次预检和逐项执行的上限，不是驱动批量上限。 */
    private static final int MAX_ITEMS = 16;
    /** 只开放现有的固定只读连接诊断，不允许按地址透传写指令。 */
    static final String DIAGNOSTIC = "DIAGNOSTIC";
    /** 与协议连接和点位扩展字段相同的参数名。 */
    private static final String ADDRESS_MODE = "addressMode";
    /** 协议声明的站号，禁止广播。 */
    static final String SLAVE_ID = "slaveId";
    /** 点位声明的寄存器区域。 */
    private static final String REGISTER_TYPE = "registerType";

    /** 连接统一字节序；当前单写编码器不能按点位覆盖。 */
    private static final String BYTE_ORDER = "byteOrder";
    /** 自定义连接串可覆盖标准目标和站号，不纳入本入口。 */
    private static final String CUSTOM_CONNECTION = "plc4xConnectionString";
    /** 当前单写不处理字序覆盖、位域及功能码覆盖。 */
    private static final List<String> UNSUPPORTED_OVERRIDES = List.of("wordOrder", "bitIndex", "functionCode");

    private final DeviceControlPolicy policy;
    private final ConfigManager config;
    private final ProtocolDescriptorRegistry protocols;
    private final CollectionManager manager;
    private final CollectionService collection;
    private final CollectionTaskGuard generations;

    /** 仅携带由服务端认证产生的主体和权限快照。 */
    record Identity(String actorId, Set<String> scopes) { }

    /** 参与相等性判断的有序目标，不持有可变配置或遥测缓存。 */
    record Target(String id, String address, int unitId, String type, PointAddressPlanner.Span span,
                  Object value, boolean readback) { }

    /** 仅保留控制目标的非凭据标识，不保存连接串或完整配置。 */
    record Endpoint(String source, String scope, String host, int port) { }

    record Binding(Identity actor, String deviceId, String protocol, Endpoint endpoint, Revision revision, Action action,
                   String command, Integer unitId, List<Target> targets) { }

    record Plan(Binding binding, long generation, long version, ProtocolCollector collector,
                Map<String, DataPoint> points) { }

    /** 仅允许预先定义的安全提示跨越应用边界。 */
    static class Rejected extends RuntimeException {
        Rejected(String message) { super(message); }
    }

    static void require(boolean permitted, String reason) {
        if (!permitted) throw new Rejected(reason);
    }

    Plan resolve(Identity actor, String id, Action action, String command, Map<String, Object> values) {
        require(actor != null && actor.actorId() != null && !actor.actorId().isBlank()
                && actor.scopes().contains("DEVICE_WRITE"), "当前身份没有设备写入权限");
        require(policy.isEnabled(), "站点未启用设备控制");
        require(validId(id) && action != null, "设备或控制类型无效");
        boolean diagnostic = action == Action.COMMAND;
        require(diagnostic ? DIAGNOSTIC.equals(command) && values.isEmpty()
                : command == null && !values.isEmpty() && values.size() <= MAX_ITEMS
                && (action == Action.BATCH || values.size() == 1) && values.keySet().stream().allMatch(DeviceControlGuard::validId),
                "仅支持固定诊断或不超过 16 个精确点位 ID 的写入");
        require(authorized(actor, id, action, values.keySet()),
                "站点未授权当前主体操作该设备、点位或命令");

        ConfigManager.DeviceConfigurationSnapshot snapshot = config.getConfigurationDeviceSnapshot(id);
        DeviceContext stored = snapshot.context();
        var running = config.getDeviceConfigurationSnapshot(id);
        DeviceContext active = running.context();
        require(matches(id, stored) && matches(id, active) && snapshot.persistedRevision() >= 0
                && snapshot.configVersion() > 0 && running.configVersion() == snapshot.configVersion()
                && sameConnection(stored, active), "无法核实设备配置与运行连接的一致性");
        DeviceRuntimeSnapshot runtime = collection.getDeviceRuntimeSnapshot(id);
        ProtocolCollector collector = manager.getCollector(id);
        require(online(id, runtime, snapshot.configVersion()) && collector != null && manager.isDeviceConnected(id),
                "设备未就绪或运行版本不一致");
        ProtocolDescriptor descriptor = protocols.resolve(stored.getDeviceInfo().getProtocolType());
        // 通用批写可能降级重发，其他驱动未建立单次写与只读回核契约，不能仅凭实现接口放行。
        require(descriptor != null && ProtocolConstant.PROTOCOL_MODBUS_TCP.equals(descriptor.code())
                && descriptor.code().equals(collector.getProtocolType()) && descriptor.collectorClass().isInstance(collector)
                && descriptor.connectionType().equals(stored.getConnectionConfig().getConnectionType())
                && descriptor.implementationState() == ProtocolCapabilityState.SUPPORTED
                && descriptor.addressPlanner() != null, "协议未开放受保护的设备控制");
        Endpoint endpoint = endpoint(stored);
        require(endpoint.equals(endpoint(active)), "连接目标或配置来源不一致");
        Revision revision = new Revision(Long.toString(snapshot.persistedRevision()), Long.toString(snapshot.configVersion()),
                Long.toString(runtime.generation()), Long.toString(runtime.getRuntimeStartedAt()));
        Map<String, DataPoint> points = index(active, values.keySet());
        List<Target> targets = new ArrayList<>();
        Integer station = null;
        if (diagnostic) {
            require(collector instanceof CommandableCollector, "当前协议不支持连接诊断");
            station = singleStation(active);
            require(station == singleStation(stored), "无法确认诊断目标站号");
        } else {
            require(descriptor.writeCapability() == ProtocolCapabilityState.SUPPORTED
                    && collector instanceof WritableCollector, "当前协议未确认可写");
            Map<String, DataPoint> configured = index(stored, values.keySet());
            for (var entry : values.entrySet()) {
                String key = entry.getKey();
                Target target = target(stored, configured.get(key), descriptor, collector, entry.getValue());
                require(target.equals(target(active, points.get(key), descriptor, collector, entry.getValue())),
                        "点位配置与运行目标不一致");
                require(targets.stream().noneMatch(previous -> previous.unitId() == target.unitId()
                        && previous.span().overlaps(target.span())), "批量写入存在重复或重叠的物理目标");
                targets.add(target);
            }
        }
        Binding binding = new Binding(actor, id, descriptor.code(), endpoint, revision, action, command, station, List.copyOf(targets));
        return new Plan(binding, runtime.generation(), snapshot.configVersion(), collector, points);
    }

    private boolean authorized(Identity actor, String id, Action action, Set<String> points) {
        return policy.isEnabled() && actor.scopes().contains("DEVICE_WRITE")
                && policy.getGrants().stream().anyMatch(g -> g.matches(actor.actorId(), id)
                && (action == Action.COMMAND ? g.diagnostic() : !points.isEmpty()
                && g.pointIds() != null && g.pointIds().containsAll(points)));
    }

    /** 每次物理请求前复核；不跨设备 I/O 持有配置读锁。 */
    boolean current(Plan plan) {
        String id = plan.binding().deviceId();
        Binding binding = plan.binding();
        if (!authorized(binding.actor(), id, binding.action(), plan.points().keySet())) return false;
        if (config.isSqlitePersistenceEnabled()) {
            var current = config.getConfigurationDeviceSnapshot(id);
            if (!matches(id, current.context()) || !binding.endpoint().equals(endpoint(current.context()))
                    || current.configVersion() != plan.version()
                    || !plan.binding().revision().persistedRevision().equals(Long.toString(current.persistedRevision()))) return false;
        }
        DeviceRuntimeSnapshot runtime = collection.getDeviceRuntimeSnapshot(id);
        return online(id, runtime, plan.version()) && runtime.generation() == plan.generation()
                && manager.getCollector(id) == plan.collector() && manager.isDeviceConnected(id)
                && config.getDeviceConfigVersion(id) == plan.version();
    }

    private boolean online(String id, DeviceRuntimeSnapshot runtime, long version) {
        return runtime != null && id.equals(runtime.deviceId()) && runtime.phase() == DeviceRuntimePhase.ONLINE
                && runtime.running() && runtime.ready() && runtime.connected() && !runtime.reconnecting()
                && runtime.generation() > 0 && runtime.configVersion() == version && generations.isCurrent(id, runtime.generation());
    }

    private boolean matches(String id, DeviceContext context) {
        return context != null && id.equals(context.getDeviceId()) && context.getDeviceInfo() != null
                && id.equals(context.getDeviceInfo().getDeviceId()) && context.getConnectionConfig() != null
                && id.equals(context.getConnectionConfig().getDeviceId());
    }

    private Endpoint endpoint(DeviceContext context) {
        DeviceConnection connection = context.getConnectionConfig();
        String host = connection.getHost();
        Integer port = connection.getPort();
        require(host != null && !host.isBlank() && host.equals(host.strip()) && port != null && port > 0 && port <= 65535
                && connection.getString(CUSTOM_CONNECTION, "").isBlank(), "无法核实标准连接目标");
        return new Endpoint(context.getDeviceInfo().getConfigSource(), context.getDeviceInfo().getSourceScope(), host, port);
    }

    private boolean sameConnection(DeviceContext stored, DeviceContext active) {
        DeviceConnection a = stored.getConnectionConfig();
        DeviceConnection b = active.getConnectionConfig();
        return Objects.equals(stored.getDeviceInfo().getProtocolType(), active.getDeviceInfo().getProtocolType())
                && Objects.equals(a.getConnectionType(), b.getConnectionType()) && Objects.equals(a.getHost(), b.getHost())
                && Objects.equals(a.getPort(), b.getPort()) && Objects.equals(a.getExtJson(), b.getExtJson())
                && Objects.equals(a.getAuthParams(), b.getAuthParams());
    }

    private static boolean validId(String value) {
        return value != null && !value.isBlank() && value.length() <= 128 && value.equals(value.strip())
                && !value.equals(".") && !value.equals("..") && value.codePoints().noneMatch(c ->
                Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
                        || Character.getType(c) == Character.SURROGATE || "/\\;?#%".indexOf(c) >= 0);
    }

    private Map<String, DataPoint> index(DeviceContext context, Set<String> ids) {
        Map<String, DataPoint> points = new HashMap<>();
        if (ids.isEmpty()) return points;
        for (DataPoint point : context.getDataPoints()) {
            if (point.getPointId() == null || !ids.contains(point.getPointId())) continue;
            require(context.getDeviceId().equals(point.getDeviceId()) && point.isEnabled() && point.isWritable(),
                    "目标点位不属于当前设备、未启用或不可写");
            require(points.putIfAbsent(point.getPointId(), point) == null, "设备内存在重复的点位 ID");
        }
        require(points.size() == ids.size(), "请使用当前设备准确的点位 ID，不接受编码或别名");
        return points;
    }

    private int singleStation(DeviceContext context) {
        int station = station(context.getConnectionConfig(), null);
        for (DataPoint point : context.getDataPoints()) {
            require(station(context.getConnectionConfig(), point) == station, "多站号设备不能执行默认站号诊断");
        }
        return station;
    }

    private int station(DeviceConnection connection, DataPoint point) {
        Object configured = point != null && point.getUnitId() != null ? point.getUnitId() : connection.getProperty(SLAVE_ID);
        String number = Objects.toString(configured, "");
        require(number.matches("[0-9]{1,3}"), "从站号无效");
        int unit = Integer.parseInt(number);
        require(unit > 0 && unit <= 247, "不支持广播或保留站号");
        return unit;
    }

    private Target target(DeviceContext context, DataPoint point, ProtocolDescriptor descriptor,
                          ProtocolCollector collector, Object value) {
        String type = point.getDataType();
        require(type != null && descriptor.dataTypes().contains(type) && point.getAddress() != null,
                "点位类型或地址不可用");
        DeviceConnection connection = context.getConnectionConfig();
        Object mode = point.getAdditionalConfig(ADDRESS_MODE);
        if (mode == null) mode = connection.getProperty(ADDRESS_MODE);
        Object family = point.getAdditionalConfig(REGISTER_TYPE);
        PointAddressPlanner.Span span;
        try {
            span = descriptor.addressPlanner().locate(new PointAddressPlanner.Point(point.getAddress(), type,
                    point.getPointCode(), null, Objects.toString(mode, null), Objects.toString(family, null)));
        } catch (RuntimeException invalid) {
            throw new Rejected("无法核实写入地址与占用范围");
        }
        require("BOOLEAN".equals(type) ? "COIL".equals(span.area()) : "HOLDING_REGISTER".equals(span.area()),
                "目标区域不支持该类型写入");
        // 驱动按整个寄存器写入，且小端单写与读取的换序路径不对称，不能把扩展字段当成已生效。
        require(UNSUPPORTED_OVERRIDES.stream().noneMatch(key -> configured(point.getAdditionalConfig(key)))
                && (!configured(point.getAdditionalConfig(BYTE_ORDER)) || "BIG_ENDIAN".equals(point.getAdditionalConfig(BYTE_ORDER)))
                && ("BOOLEAN".equals(type) || "BIG_ENDIAN".equals(connection.getProperty(BYTE_ORDER, "BIG_ENDIAN"))),
                "当前点位的位域、功能码或字节序不能安全写入");
        validateValue(point, value);
        return new Target(point.getPointId(), point.getAddress(), station(connection, point), type, span, value,
                "RW".equals(point.getReadWrite()) && collector instanceof ReadableCollector);
    }

    private boolean configured(Object value) {
        return value != null && !value.equals("");
    }

    /** 只放行现有转换器与编码器均能无歧义处理的标量，不允许字符串强转、窄化截断或未知类型回退。 */
    private void validateValue(DataPoint point, Object value) {
        require((point.getScalingFactor() == null || point.getScalingFactor() == 1.0)
                && (point.getOffset() == null || point.getOffset() == 0.0), "未开放带缩放或偏移的点位控制");
        String type = point.getDataType();
        require("BOOLEAN".equals(type) ? value instanceof Boolean : value instanceof Number, "拟写值与点位类型不符");
        BigDecimal number = value instanceof Boolean flag ? (flag ? BigDecimal.ONE : BigDecimal.ZERO)
                : new BigDecimal(value.toString());
        double d = number.doubleValue();
        require(Double.isFinite(d) && number.precision() <= 32 && Math.abs((long) number.scale()) <= 350
                && (point.getMinValue() == null || Double.isFinite(point.getMinValue()))
                && (point.getMaxValue() == null || Double.isFinite(point.getMaxValue())) && point.isValueValid(d),
                "拟写值超出配置范围");
        boolean valid = switch (type) {
            case "BOOLEAN" -> true;
            case "INT16" -> integer(number, Short.MIN_VALUE, Short.MAX_VALUE);
            case "UINT16" -> integer(number, 0, 65535);
            case "INT32" -> integer(number, Integer.MIN_VALUE, Integer.MAX_VALUE);
            case "UINT32" -> integer(number, 0, 4294967295L);
            case "FLOAT", "FLOAT32" -> Float.isFinite((float) d) && point.isValueValid((double) (float) d)
                    && number.compareTo(new BigDecimal(Float.toString((float) d))) == 0;
            case "DOUBLE", "FLOAT64" -> number.compareTo(BigDecimal.valueOf(d)) == 0;
            default -> false;
        };
        require(valid, "拟写值不能由当前点位类型安全表示");
    }

    private boolean integer(BigDecimal value, long min, long max) {
        return value.stripTrailingZeros().scale() <= 0 && value.compareTo(BigDecimal.valueOf(min)) >= 0
                && value.compareTo(BigDecimal.valueOf(max)) <= 0;
    }
}
