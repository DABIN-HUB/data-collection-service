package com.wangbin.collector.api.application.debug;

import com.wangbin.collector.api.application.debug.DeviceDebug.*;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.domain.entity.DeviceConnection;
import com.wangbin.collector.common.domain.entity.DeviceInfo;
import com.wangbin.collector.core.config.protocol.ProtocolDescriptorRegistry;
import com.wangbin.collector.core.config.validator.ProtocolConnectionValidator;
import com.wangbin.collector.core.connection.factory.ConnectionFactory;
import com.wangbin.collector.core.debug.DebugProtocol;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 仅保留单个部署目标的一个任务。校验、提交、查询、取消分别核验当前主体。 */
@Service
@EnableConfigurationProperties(DeviceDebugGrant.class)
public final class DeviceDebugApplicationService implements DisposableBean {
    private final DeviceDebugGrant grant;
    private final ProtocolDescriptorRegistry registry;
    private final ProtocolConnectionValidator validator;
    private final ConnectionFactory factory;
    private final Map<String, DebugProtocol> protocols;
    private final ExecutorService workers;
    private final ScheduledExecutorService clock;
    private DebugTask current;
    private boolean stopping;

    public DeviceDebugApplicationService(DeviceDebugGrant grant, ProtocolDescriptorRegistry registry,
                                         ProtocolConnectionValidator validator, ConnectionFactory factory,
                                         List<DebugProtocol> protocols,
                                         @Qualifier("ioIntensiveExecutor") ExecutorService workers,
                                         @Qualifier("monitorExecutor") ScheduledExecutorService clock) {
        this.grant = grant;
        this.registry = registry;
        this.validator = validator;
        this.factory = factory;
        this.protocols = protocols.stream().collect(Collectors.toUnmodifiableMap(DebugProtocol::protocol, Function.identity()));
        this.workers = workers;
        this.clock = clock;
    }

    public synchronized Snapshot submit(String actor, Request request) {
        requireOwner(actor, request.deviceId());
        require(id(request.draftId()) && request.action() != null, "请提供当前草稿标识和调试动作。");
        require(request.protocol() != null && request.protocol().equals(grant.protocol())
                && request.protocol().equals(registry.canonicalProtocol(request.protocol()))
                && request.endpoint() != null && request.endpoint().equals(grant.endpoint())
                && request.options().equals(grant.options()), "协议、端点或连接选项与授权不一致，请联系管理员核对。");
        DebugProtocol protocol = protocols.get(request.protocol());
        var descriptor = registry.resolve(request.protocol());
        require(protocol != null && descriptor != null && descriptor.implemented() && descriptor.capabilities() != null
                && descriptor.capabilities().supportsIsolatedRead(), "该协议不支持隔离调试，不抢占串口或独占连接。");
        boolean check = request.action() == Action.CHECK;
        require(check || request.confirmed(), "执行前请确认本次目标。");
        boolean browse = request.action() == Action.BROWSE;
        require(browse ? descriptor.capabilities().isolatedBrowse() && descriptor.browseCapability().isAvailable()
                && protocol.supportsBrowse() && text(request.browseRoot(), 160)
                && request.browseRoot().equals(grant.browseRoot()) : request.browseRoot() == null,
                "未授权此浏览起点，仅支持指定节点下的一级浏览。");
        int limit = Math.min(16, registry.resolveBatchPolicy(request.protocol()).maxBatchSize());
        require(request.action() == Action.READ ? !request.points().isEmpty() && request.points().size() <= limit
                : request.points().isEmpty(), "选择的点数与动作不匹配，单次试读上限为 " + limit + "。");
        if (!check && current != null && !current.available()) throw new Rejected("调试目标忙或尚未完成清理，请稍后核查。");
        DebugProtocol.Target target = target(request, protocol);
        Map<String, DataPoint> points = prepare(request, protocol, target.connection());
        Ticket ticket = new Ticket(UUID.randomUUID().toString(), request.deviceId(), request.draftId());
        if (check) return new Snapshot(ticket, Action.CHECK, State.VALIDATED, null, "授权与连接参数校验通过，未发起通信。",
                0, 0, 0, Cleanup.NOT_OPENED, List.of(), List.of(), List.of());
        DebugTask task = new DebugTask(ticket, request, protocol, target, points,
                browse ? browseIndex(request, protocol, target.connection()) : Map.of());
        current = task;
        task.start(workers, clock);
        return task.snapshot();
    }

    public synchronized Snapshot progress(String actor, Ticket ticket, boolean cancel) {
        requireOwner(actor, ticket.deviceId());
        require(current != null && current.matches(ticket), "任务已过期或不属于当前草稿，请重新确认。");
        if (cancel) current.cancel();
        return current.snapshot();
    }

    /** 不继承设备配置或原连接凭据；仅接收无歧义的内网 IPv4、显式端口和规范路径。 */
    private DebugProtocol.Target target(Request request, DebugProtocol protocol) {
        try {
            URI uri = URI.create(request.endpoint());
            String host = uri.getHost();
            require(text(request.endpoint(), 240) && host != null && uri.getPort() > 0 && uri.getPort() <= 65535
                    && uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null
                    && uri.getRawAuthority().equals(host + ":" + uri.getPort())
                    && uri.getRawPath().matches("(?:/[A-Za-z0-9._~-]+)*/?") && uri.normalize().equals(uri),
                    "仅支持明确的内网地址、端口和路径，不能携带凭据、查询串或片段。");
            String[] octets = host.split("\\.");
            require(octets.length == 4 && !host.endsWith("."), "不允许域名或地址列表。");
            for (String part : octets) require(part.matches("0|[1-9][0-9]{0,2}") && Integer.parseInt(part) <= 255,
                    "仅允许规范 IPv4 地址。");
            int second = Integer.parseInt(octets[1]);
            require((host.startsWith("10.") || host.startsWith("192.168.")
                    || (host.startsWith("172.") && second >= 16 && second <= 31))
                    && !octets[3].equals("0") && !octets[3].equals("255"), "仅支持明确授权的内网单播地址。");
            DeviceInfo device = new DeviceInfo();
            device.setDeviceId(request.deviceId());
            device.setProtocolType(request.protocol());
            DeviceConnection connection = new DeviceConnection();
            connection.setDeviceId(request.deviceId());
            connection.setHost(host);
            connection.setPort(uri.getPort());
            connection.setConnectTimeout(3000);
            connection.setReadTimeout(3000);
            connection.setTimeout(3000);
            connection.setRetries(0);
            connection.setAutoReconnect(false);
            connection.setExtJson(new LinkedHashMap<>());
            protocol.configure(uri, request.options(), connection);
            validator.validate(device, connection);
            return new DebugProtocol.Target(device, connection, factory, System.nanoTime() + TimeUnit.SECONDS.toNanos(20));
        } catch (Rejected failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw new Rejected("连接参数无效或超出隔离模式支持范围，请核对协议、端口及安全设置。");
        }
    }

    /** 浏览结果不携带物理类型，只有本地授权声明能决定试读身份；有歧义时不猜测。 */
    private Map<String, BrowsePoint> browseIndex(Request request, DebugProtocol protocol, DeviceConnection connection) {
        Map<String, BrowsePoint> byAddress = new LinkedHashMap<>();
        Set<String> identities = new HashSet<>();
        var types = registry.resolve(request.protocol()).dataTypes();
        for (var row : grant.readable()) {
            require(id(row.pointId()) && identities.add(row.pointId()) && text(row.address(), 160)
                            && !byAddress.containsKey(row.address()) && text(row.dataType(), 32) && types.contains(row.dataType()),
                    "浏览授权中的点位标识、类型或地址无效或重复，请管理员核对。");
            DataPoint point = new DataPoint();
            point.setDeviceId(request.deviceId());
            point.setPointId(row.pointId());
            point.setAddress(row.address());
            point.setDataType(row.dataType());
            point.setReadWrite("R");
            point.setAdditionalConfig(new LinkedHashMap<>(row.options()));
            try {
                protocol.validate(point, connection);
            } catch (RuntimeException invalid) {
                throw new Rejected("浏览授权中包含不支持的地址或解码选项，请管理员核对。");
            }
            byAddress.put(row.address(), new BrowsePoint(row.pointId(), row.address(), row.dataType(), row.options()));
        }
        return Map.copyOf(byAddress);
    }

    /** 点身份或授权不一致拒绝整批；已授权但解析失败的行保留独立结果。 */
    private Map<String, DataPoint> prepare(Request request, DebugProtocol protocol, DeviceConnection connection) {
        Set<String> seen = new HashSet<>();
        Map<String, DataPoint> valid = new LinkedHashMap<>();
        for (Point input : request.points()) {
            require(id(input.pointId()) && seen.add(input.pointId()) && text(input.address(), 160)
                    && text(input.dataType(), 32) && (input.unit() == null || input.unit().length() <= 32)
                    && ("R".equals(input.readWrite()) || "RW".equals(input.readWrite())),
                    "点位身份重复、读权限不明确、只写或地址类型无效，请核对所选行。");
            var key = new DeviceDebugGrant.Readable(input.pointId(), input.address(), input.dataType(), input.options());
            require(grant.readable().contains(key), "包含未授权点位，须逐项核对点位标识、地址、类型和解码选项。");
            DataPoint point = new DataPoint();
            point.setDeviceId(request.deviceId());
            point.setPointId(input.pointId());
            point.setDataType(input.dataType());
            point.setReadWrite(input.readWrite());
            point.setAddress(input.address());
            point.setUnitId(input.unitId());
            point.setScalingFactor(input.scalingFactor());
            point.setOffset(input.offset());
            point.setPrecision(input.precision());
            point.setAdditionalConfig(new LinkedHashMap<>(input.options()));
            try {
                if (input.precision() != null && (input.precision() < 0 || input.precision() > 308)
                        || input.scalingFactor() != null && !Double.isFinite(input.scalingFactor())
                        || input.offset() != null && !Double.isFinite(input.offset())) continue;
                protocol.validate(point, connection);
                valid.put(input.pointId(), point);
            } catch (RuntimeException invalid) {
                // 不向驱动提交此行；任务按原始顺序投影未评估原因。
            }
        }
        return Map.copyOf(valid);
    }

    private void requireOwner(String actor, String deviceId) {
        require(!stopping && grant.enabled() && grant.isolatedNonExclusive(), "未启用专用非独占目标，禁止调试。");
        require(text(actor, 160) && actor.equals(grant.actorId()) && id(deviceId) && deviceId.equals(grant.deviceId()),
                "未授予当前主体对该本地设备的调试权限。");
    }

    private static boolean id(String value) {
        return value != null && value.matches("[A-Za-z0-9_.:-]{1,96}");
    }

    private static boolean text(String value, int max) {
        return value != null && !value.isBlank() && value.length() <= max && value.equals(value.strip())
                && value.chars().noneMatch(Character::isISOControl);
    }

    private static void require(boolean valid, String reason) {
        if (!valid) throw new Rejected(reason);
    }

    @Override
    public synchronized void destroy() {
        stopping = true;
        if (current != null) current.expire();
    }
}
