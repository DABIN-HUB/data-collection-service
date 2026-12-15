package com.wangbin.collector.core.collector.protocol.modbus.base;


import com.wangbin.collector.common.constant.CommonMapKeys;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.domain.entity.DeviceConnection;
import com.wangbin.collector.common.enums.DataType;
import com.wangbin.collector.common.enums.Parity;
import com.wangbin.collector.core.collector.protocol.base.ConnectionBackedCollector;
import com.wangbin.collector.core.collector.protocol.modbus.domain.ModbusAddress;
import com.wangbin.collector.core.collector.protocol.modbus.domain.ModbusAddressMode;
import com.wangbin.collector.core.collector.protocol.modbus.domain.ModbusAddressParser;
import com.wangbin.collector.core.collector.protocol.modbus.domain.RegisterType;
import com.wangbin.collector.core.collector.protocol.modbus.plan.ModbusReadPlan;
import com.wangbin.collector.core.collector.protocol.modbus.plan.ModbusReadPlanBuilder;
import com.wangbin.collector.core.collector.protocol.modbus.plan.PointOffset;
import com.wangbin.collector.core.collector.protocol.modbus.utils.ModbusUtils;
import com.wangbin.collector.core.collector.scheduler.CollectionTaskGuard;
import com.wangbin.collector.core.connection.adapter.ConnectionAdapter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;

import java.nio.ByteOrder;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/**
 * Modbus采集器抽象基类
 */
@Slf4j
public abstract class AbstractModbusCollector extends ConnectionBackedCollector {

    private static final int MAX_WRITE_REGISTERS = 123;
    private static final int MAX_WRITE_COILS = 1968;

    protected int timeout = 3000;
    protected volatile List<ModbusReadPlan> readPlans = List.of();
    private volatile ReadIndex readIndex = new ReadIndex(null, Map.of());
    protected CollectionTaskGuard requestTaskGuard;

    // 订阅缓存
    protected final Map<RegisterType, Map<Integer, DataPoint>> registerCache = new ConcurrentHashMap<>();
    private Executor modbusReadExecutor;

    @Autowired(required = false)
    public void setRequestTaskGuard(CollectionTaskGuard guard) {
        requestTaskGuard = guard;
    }

    /** 保留已有执行器注入接口；批读本身不向采集池二次提交。 */
    @Autowired(required = false)
    public void setModbusReadExecutor(@Qualifier("asyncCollectorExecutor") Executor modbusReadExecutor) {
        this.modbusReadExecutor = modbusReadExecutor;
    }

    // =============== 公共方法 ===============

    /**
     * 构建执行计划
     * @param 点位
     */
    @Override
    protected void buildReadPlans(String deviceId, List<DataPoint> points) {
        List<ModbusReadPlan> plans = ModbusReadPlanBuilder.build(deviceId,
                points,
                this::resolveUnitId,
                this::parseModbusAddressForPoint
        );
        // 只在计划重建时索引全表，小批次不扫描其他站号或未到期的点。
        Map<String, PlannedPoint> index = new HashMap<>();
        for (ModbusReadPlan plan : plans) {
            for (PointOffset offset : plan.getPointOffsets()) {
                index.put(offset.getPointId(), new PlannedPoint(plan, offset));
            }
        }
        readIndex = new ReadIndex(deviceId, Collections.unmodifiableMap(index));
        readPlans = plans;
        log.info("Modbus 读取计划构建完成，计划数: {}", plans.size());
    }

    private record ReadIndex(String deviceId, Map<String, PlannedPoint> byPoint) {
    }

    private record PlannedPoint(ModbusReadPlan plan, PointOffset offset) {
        ModbusAddress address() {
            return new ModbusAddress(plan.getRegisterType(), plan.getStartAddress() + offset.getOffset());
        }
    }

    protected ModbusAddress parseModbusAddressForPoint(DataPoint point, String address) {
        DeviceConnection connection = getCurrentConnectionConfig();
        Object configuredMode = point.getAdditionalConfig("addressMode");
        if (configuredMode == null && connection != null) configuredMode = connection.getProperty("addressMode");
        ModbusAddressMode mode = ModbusAddressMode.from(configuredMode);
        Object configuredType = point.getAdditionalConfig("registerType");
        return ModbusAddressParser.parse(address, mode, ModbusAddressParser.resolveRegisterType(configuredType));
    }

    public ModbusAddress parseModbusAddress(String addressStr) {
        return ModbusAddressParser.parse(addressStr, ModbusAddressMode.AUTO_COMPAT, null);
    }

    /**
     * 获取UnitId
     * @param 点位
     * @return 处理结果
     */
    protected int resolveUnitId(DataPoint point) {
        if (point.getUnitId() != null) {
            return point.getUnitId();
        }
        DeviceConnection connection = getCurrentConnectionConfig();
        return connection != null ? connection.getInt("slaveId", 1) : 1;
    }

    /**
     * 获取设备状态信息
     */
    protected Map<String, Object> getBaseDeviceStatus(String protocolType) {
        Map<String, Object> status = new HashMap<>();
        status.put(CommonMapKeys.PROTOCOL, protocolType);
        DeviceConnection connection = getCurrentConnectionConfig();
        assert connection != null;
        Object configuredSlaveId = connection.getProperty("slaveId");
        status.put(CommonMapKeys.HOST, connection.getHost());
        status.put(CommonMapKeys.PORT, connection.getPort());
        status.put("slaveId", configuredSlaveId != null ? String.valueOf(configuredSlaveId) : "1");
        status.put(CommonMapKeys.TIMEOUT, timeout);
        status.put("clientConnected", isConnected());

        // 统计订阅信息
        int totalSubscribed = 0;
        Map<String, Integer> subscribedByType = new HashMap<>();
        for (Map.Entry<RegisterType, Map<Integer, DataPoint>> entry : registerCache.entrySet()) {
            int count = entry.getValue().size();
            subscribedByType.put(entry.getKey().name(), count);
            totalSubscribed += count;
        }
        status.put(CommonMapKeys.SUBSCRIBED_POINTS, totalSubscribed);
        status.put("subscribedByType", subscribedByType);

        return status;
    }

    /** 在外层采集任务的线程和连接租约内顺序执行，不等待同池子任务。 */
    @Override
    protected Map<String, Object> doReadPoints(List<DataPoint> points) {
        if (points == null || points.isEmpty()) return Map.of();
        ReadIndex index = readIndex;
        String deviceId = deviceInfo != null ? deviceInfo.getDeviceId() : index.deviceId();
        if (deviceId == null) return Map.of();
        long generation = runtimeGeneration;
        BooleanSupplier sourceCurrent = captureBatchSource(deviceId);
        Map<String, Object> results = new LinkedHashMap<>();
        Map<ModbusReadPlan, List<DataPoint>> groups = new LinkedHashMap<>();
        Set<String> requested = new HashSet<>();
        for (DataPoint point : points) {
            if (!batchTaskCurrent(deviceId, generation)) return results;
            if (point == null || point.getPointId() == null || point.getPointId().isBlank()
                    || !requested.add(point.getPointId())) continue;
            PlannedPoint planned = index.byPoint().get(point.getPointId());
            try {
                ModbusAddress address = parseModbusAddressForPoint(point, point.getAddress());
                if (planned == null || !Objects.equals(deviceId, point.getDeviceId())
                        || !Objects.equals(deviceId, planned.plan().getDeviceId())
                        || planned.plan().getUnitId() != resolveUnitId(point)
                        || !planned.address().equals(address)
                        || !Objects.equals(planned.offset().getDataType(), point.getDataType())) {
                    throw new IllegalArgumentException("点位与当前 Modbus 读取计划不匹配");
                }
                groups.computeIfAbsent(planned.plan(), ignored -> new ArrayList<>()).add(point);
            } catch (Exception error) {
                recordReadFailure(results, List.of(point.getPointId()), error);
            }
        }
        for (var group : groups.entrySet()) {
            ModbusReadPlan original = group.getKey();
            // 只在原计划内拆分，不能越过被剔除的地址，也不能合并相邻的限长分帧。
            List<ModbusReadPlan> selected = group.getValue().size() == original.getPointOffsets().size()
                    ? List.of(original)
                    : ModbusReadPlanBuilder.build(deviceId, group.getValue(), ignored -> original.getUnitId(),
                            (point, ignored) -> index.byPoint().get(point.getPointId()).address());
            for (ModbusReadPlan plan : selected) {
                // 配置核对可能等待读锁，返回后再校验任务截止与代次。
                if (!sourceCurrent.getAsBoolean() || readIndex != index || !batchTaskCurrent(deviceId, generation)) {
                    return results;
                }
                processReadPlan(plan, results);
            }
        }
        return results;
    }

    /** 回执包含调度层的单调截止时间，不能按站号或分帧重新开始计时。 */
    protected boolean batchTaskCurrent(String deviceId, long generation) {
        if (Thread.currentThread().isInterrupted() || runtimeGeneration != generation) return false;
        if (requestTaskGuard == null) return true;
        var task = requestTaskGuard.captureCurrentContext();
        return (task == null || (Objects.equals(task.deviceId(), deviceId) && task.generation() == generation
                && (task.receipt() == null || !task.receipt().isCancelled())))
                && (generation == 0L || requestTaskGuard.isCurrent(deviceId, generation));
    }

    /** 整批绑定原配置和原连接；不持有配置锁或连接锁等待网络。 */
    protected BooleanSupplier captureBatchSource(String deviceId) {
        long version = runtimeConfigVersion;
        ConnectionAdapter<?> adapter = connectionManager == null ? null : connectionManager.getConnection(deviceId);
        Object client = adapter == null ? null : adapter.getClient();
        return () -> runtimeConfigVersion == version
                && (configManager == null || configManager.getDeviceConfigVersion(deviceId) == version)
                && (connectionManager == null || (adapter != null && connectionManager.getConnection(deviceId) == adapter
                    && client != null && adapter.getClient() == client)) && isConnected();
    }

    /**
     * 批量写入点位
     */
    @Override
    protected Map<String, Boolean> doWritePoints(Map<DataPoint, Object> points) throws Exception {
        Map<String, Boolean> results = new HashMap<>();
        Map<BatchKey, List<WriteEntry>> grouped = new LinkedHashMap<>();

        for (Map.Entry<DataPoint, Object> entry : points.entrySet()) {
            DataPoint point = entry.getKey();
            Object value = entry.getValue();

            try {
                ModbusAddress address = parseModbusAddressForPoint(point, point.getAddress());
                RegisterType type = address.getRegisterType();

                if (type != RegisterType.COIL && type != RegisterType.HOLDING_REGISTER) {
                    boolean success = doWritePoint(point, value);
                    results.put(point.getPointId(), success);
                    continue;
                }

                int unitId = resolveBatchUnitId(point);
                int registerCount = DataType.fromString(point.getDataType()).getRegisterCount();
                BatchKey key = new BatchKey(unitId, type);
                grouped.computeIfAbsent(key, k -> new ArrayList<>())
                        .add(new WriteEntry(point, value, address.getAddress(), registerCount));
            } catch (Exception e) {
                log.error("解析写入点位失败: {}", point.getPointName(), e);
                results.put(point.getPointId(), false);
            }
        }

        for (Map.Entry<BatchKey, List<WriteEntry>> batch : grouped.entrySet()) {
            List<WriteEntry> entries = batch.getValue();
            entries.sort(Comparator.comparingInt(WriteEntry::address));
            processWriteBatch(batch.getKey(), entries, results);
        }

        return results;
    }

    /**
     * 订阅点位
     */
    @Override
    protected void doSubscribe(List<DataPoint> points) {
        log.info("Modbus订阅: 数量={}", points.size());

        for (DataPoint point : points) {
            try {
                ModbusAddress address = parseModbusAddressForPoint(point, point.getAddress());
                RegisterType type = address.getRegisterType();

                registerCache.computeIfAbsent(type, k -> new ConcurrentHashMap<>())
                        .put(address.getAddress(), point);
            } catch (Exception e) {
                log.error("订阅点位失败: {}", point.getAddress(), e);
            }
        }
    }

    /**
     * 取消订阅
     */
    @Override
    protected void doUnsubscribe(List<DataPoint> points) {
        log.info("取消Modbus订阅: 数量={}", points.size());

        if (points.isEmpty()) {
            registerCache.clear();
        } else {
            for (DataPoint point : points) {
                try {
                    ModbusAddress address = parseModbusAddressForPoint(point, point.getAddress());
                    RegisterType type = address.getRegisterType();

                    Map<Integer, DataPoint> typeCache = registerCache.get(type);
                    if (typeCache != null) {
                        typeCache.remove(address.getAddress());

                        if (typeCache.isEmpty()) {
                            registerCache.remove(type);
                        }
                    }
                } catch (Exception e) {
                    log.error("取消订阅点位失败: {}", point.getAddress(), e);
                }
            }
        }
    }

    /** 通信错误只影响当前帧；解码错误只影响当前点。 */
    private void processReadPlan(ModbusReadPlan plan, Map<String, Object> results) {
        byte[] raw;
        try {
            raw = getModbusTransport().read(
                    plan.getUnitId(),
                    plan.getRegisterType(),
                    plan.getStartAddress(),
                    plan.getQuantity());
        } catch (Exception error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            recordReadFailure(results, plan.getPointOffsets().stream().map(PointOffset::getPointId).toList(), error);
            return;
        }
        boolean bits = plan.getRegisterType() == RegisterType.COIL || plan.getRegisterType() == RegisterType.DISCRETE_INPUT;
        for (PointOffset offset : plan.getPointOffsets()) {
            try {
                Object value = bits ? ModbusUtils.parseCoilValue(raw, offset.getOffset(), getModbusParity())
                        : ModbusUtils.parseValue(raw, offset.getOffset(), DataType.valueOf(offset.getDataType()),
                                getModbusByteOrder());
                if (value == null) throw new IllegalStateException("Modbus 响应缺少点位值");
                results.put(offset.getPointId(), value);
            } catch (Exception error) {
                recordReadFailure(results, List.of(offset.getPointId()), error);
            }
        }
    }

    /** 普通模板保留缺值语义，支持失败快照的实现可回填原异常。 */
    protected void recordReadFailure(Map<String, Object> results, List<String> pointIds, Exception error) {
        log.error("Modbus 读取失败: 设备={}, 首点={}, 点数={}", deviceInfo != null ? deviceInfo.getDeviceId() : null,
                pointIds.get(0), pointIds.size(), error);
    }

    /**
     * 处理当前业务流程。
     */
    private void processWriteBatch(BatchKey key,List<WriteEntry> entries,Map<String, Boolean> results) {
        int limit = key.registerType == RegisterType.COIL ? MAX_WRITE_COILS : MAX_WRITE_REGISTERS;
        List<WriteEntry> chunk = new ArrayList<>();
        int chunkStart = -1;
        int chunkQuantity = 0;

        for (WriteEntry entry : entries) {
            if (chunk.isEmpty()) {
                chunk.add(entry);
                chunkStart = entry.address();
                chunkQuantity = entry.registerCount();
                continue;
            }

            int expectedAddress = chunkStart + chunkQuantity;
            boolean contiguous = entry.address() == expectedAddress;
            boolean exceeds = chunkQuantity + entry.registerCount() > limit;

            if (!contiguous || exceeds) {
                flushWriteChunk(key, chunkStart, chunk, results);
                chunk = new ArrayList<>();
                chunk.add(entry);
                chunkStart = entry.address();
                chunkQuantity = entry.registerCount();
            } else {
                chunk.add(entry);
                chunkQuantity += entry.registerCount();
            }
        }

        if (!chunk.isEmpty()) {
            flushWriteChunk(key, chunkStart, chunk, results);
        }
    }

    /**
     * 执行当前业务逻辑。
     */
    private void flushWriteChunk(BatchKey key,int startAddress,List<WriteEntry> chunk,Map<String, Boolean> results) {
        if (chunk.isEmpty()) {
            return;
        }

        if (chunk.size() == 1) {
            writeEntriesIndividually(chunk, results);
            return;
        }

        boolean success = key.registerType == RegisterType.COIL
                ? writeCoilChunk(key.unitId, startAddress, chunk)
                : writeHoldingChunk(key.unitId, startAddress, chunk);

        if (success) {
            chunk.forEach(entry -> results.put(entry.point().getPointId(), true));
        } else {
            writeEntriesIndividually(chunk, results);
        }
    }

    /**
     * 写入或持久化业务数据。
     */
    private void writeEntriesIndividually(List<WriteEntry> chunk,
                                          Map<String, Boolean> results) {
        for (WriteEntry entry : chunk) {
            try {
                boolean single = doWritePoint(entry.point(), entry.value());
                results.put(entry.point().getPointId(), single);
            } catch (Exception e) {
                log.error("单点写入失败: {}", entry.point().getPointName(), e);
                results.put(entry.point().getPointId(), false);
            }
        }
    }

    /**
     * 写入或持久化业务数据。
     */
    private boolean writeCoilChunk(int unitId, int startAddress, List<WriteEntry> chunk) {
        try {
            List<Boolean> values = new ArrayList<>();
            for (WriteEntry entry : chunk) {
                values.add(asBoolean(entry.value()));
            }
            byte[] coilBytes = ModbusUtils.buildCoilBytes(values, getModbusParity());
            return getModbusTransport().writeMultipleCoils(unitId, startAddress, values.size(), coilBytes);
        } catch (Exception e) {
            log.error("批量写线圈失败: unitId={}, startAddress={}", unitId, startAddress, e);
            return false;
        }
    }

    /**
     * 写入或持久化业务数据。
     */
    private boolean writeHoldingChunk(int unitId, int startAddress, List<WriteEntry> chunk) {
        try {
            short[] registers = buildRegisterBuffer(chunk);
            return getModbusTransport().writeMultipleRegisters(unitId, startAddress, registers);
        } catch (Exception e) {
            log.error("批量写保持寄存器失败: unitId={}, startAddress={}", unitId, startAddress, e);
            return false;
        }
    }

    /**
     * 创建并返回业务对象。
     */
    private short[] buildRegisterBuffer(List<WriteEntry> chunk) {
        int total = chunk.stream().mapToInt(WriteEntry::registerCount).sum();
        short[] buffer = new short[total];
        int offset = 0;
        for (WriteEntry entry : chunk) {
            short[] values = ModbusUtils.valueToRegisters(
                    entry.value(),
                    entry.point().getDataType(),
                    getModbusByteOrder());
            System.arraycopy(values, 0, buffer, offset, values.length);
            offset += values.length;
        }
        return buffer;
    }

    /**
     * 执行当前业务逻辑。
     */
    private boolean asBoolean(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof Number number) {
            return number.intValue() != 0;
        }
        if (value instanceof String str) {
            return Boolean.parseBoolean(str);
        }
        throw new IllegalArgumentException("无法转换为布尔值: " + value);
    }

    /**
     * 解析或转换业务数据。
     */
    protected int resolveBatchUnitId(DataPoint point) {
        return resolveUnitId(point);
    }

    /** 兼容已有子类的执行器查询；无注入时不再创建后台线程池。 */
    protected Executor resolveModbusReadExecutor() {
        return modbusReadExecutor != null ? modbusReadExecutor : Runnable::run;
    }

    protected abstract ModbusTransport getModbusTransport();

    protected abstract ByteOrder getModbusByteOrder();

    protected abstract Parity getModbusParity();

    /**
     * 定义当前模块的不可变数据记录。
     */
    private record BatchKey(int unitId, RegisterType registerType) {
    }

    /**
     * 定义当前模块的不可变数据记录。
     */
    private record WriteEntry(DataPoint point,
                              Object value,
                              int address,
                              int registerCount) {
    }

    /**
     * 检查连接状态
     */
    public abstract boolean isConnected();

}
