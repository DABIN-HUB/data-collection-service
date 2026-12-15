package com.wangbin.collector.core.collector.protocol.base;


import com.wangbin.collector.common.constant.CommonMapKeys;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.domain.entity.DeviceConnection;
import com.wangbin.collector.common.domain.entity.DeviceInfo;
import com.wangbin.collector.common.domain.enums.DataQuality;
import com.wangbin.collector.common.exception.CollectorException;
import com.wangbin.collector.core.collector.converter.CollectorValueConverter;
import com.wangbin.collector.core.collector.telemetry.CollectorTelemetryMetadataEnricher;
import com.wangbin.collector.core.config.CollectorProperties;
import com.wangbin.collector.core.config.manager.ConfigManager;
import com.wangbin.collector.core.config.model.DeviceContext;
import com.wangbin.collector.core.collector.ingress.TelemetryIngressService;
import com.wangbin.collector.core.collector.runtime.AcquisitionRuntimeTracker;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.TimeSource;
import com.wangbin.collector.core.processor.ProcessResultMetadataKeys;
import com.wangbin.collector.core.collector.runtime.SubscriptionFallbackStrategy;
import com.wangbin.collector.core.collector.runtime.SubscriptionRuntimeMode;
import com.wangbin.collector.core.port.DeviceDataActivityReporter;
import org.springframework.beans.factory.annotation.Autowired;
import com.wangbin.collector.core.cache.aspect.InvocationProcessResultSource;
import com.wangbin.collector.core.connection.manager.ConnectionManager;
import com.wangbin.collector.core.port.ExceptionReporter;
import com.wangbin.collector.core.processor.DataQualityProcessor;
import com.wangbin.collector.core.processor.ProcessContext;
import com.wangbin.collector.core.processor.ProcessResult;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * 基础采集器抽象类
 */
@Slf4j
public abstract class BaseCollector implements ProtocolCollector,
        ReadableCollector,
        WritableCollector,
        SubscribableCollector,
        CommandableCollector,
        ReadPlanCapable,
        InvocationProcessResultSource {

    @Getter
    protected DeviceInfo deviceInfo;
    protected CollectorProperties collectorProperties;
    protected ConnectionManager connectionManager;
    protected ConfigManager configManager;
    protected DataQualityProcessor dataQualityProcessor;
    protected ExceptionReporter exceptionReporter;
    protected TelemetryIngressService telemetryIngressService;
    protected DeviceDataActivityReporter deviceDataActivityReporter;
    private AcquisitionRuntimeTracker acquisitionRuntimeTracker;
    private volatile AcquisitionRuntimeTracker.DriverReadObservation driverReadObservation;

    @Autowired(required = false)
    public void setAcquisitionRuntimeTracker(AcquisitionRuntimeTracker tracker) {
        this.acquisitionRuntimeTracker = tracker;
    }

    /** 在本代采集窗口建立后由已接入的驱动显式绑定，未接入者不报告零次。 */
    protected final void bindDriverReadObservation() {
        driverReadObservation = acquisitionRuntimeTracker == null || deviceInfo == null ? null
                : acquisitionRuntimeTracker.bindDriverReads(deviceInfo.getDeviceId(), runtimeGeneration);
    }

    /** 请求构建成功后、调用驱动读取前记录一次；不依赖响应成功，不含驱动内部拆包或重试。 */
    protected final void recordDriverReadRequest() {
        var observation = driverReadObservation;
        if (observation != null) observation.started();
    }

    /** 子类仅在真实协议握手/订阅确认后调用，代次不匹配的旧采集器事件会被忽略。 */
    protected void reportProtocolReady() {
        if (acquisitionRuntimeTracker != null && deviceInfo != null) {
            acquisitionRuntimeTracker.recordProtocolReady(deviceInfo.getDeviceId(), runtimeGeneration);
        }
    }

    /** 子类在局部请求失败且仍有其他点可继续采集时报告逐点失败。 */
    protected void reportPointFailure(DataPoint point, String reason) {
        if (acquisitionRuntimeTracker != null && deviceInfo != null && point != null) {
            acquisitionRuntimeTracker.recordPointFailure(deviceInfo.getDeviceId(), runtimeGeneration,
                    point.getPointId(), reason, System.currentTimeMillis());
        }
    }

    /** 订阅 ACK 只更新原代次的有效期，不计为新的点位采样。 */
    protected void reportEventLease(DataPoint point, long generation, long expiresAt) {
        if (acquisitionRuntimeTracker != null && deviceInfo != null && point != null) {
            acquisitionRuntimeTracker.recordEventLease(deviceInfo.getDeviceId(), generation,
                    point.getPointId(), expiresAt);
        }
    }

    @Autowired(required = false)
    public void setDeviceDataActivityReporter(DeviceDataActivityReporter reporter) {
        this.deviceDataActivityReporter = reporter;
    }

    /**
     * 注入采集器通用依赖。
     */
    @Autowired
    public void setBaseCollectorDependencies(CollectorProperties collectorProperties,
                                             ConnectionManager connectionManager,
                                             ConfigManager configManager,
                                             DataQualityProcessor dataQualityProcessor,
                                             ObjectProvider<ExceptionReporter> exceptionReporterProvider,
                                             ObjectProvider<TelemetryIngressService> telemetryIngressServiceProvider) {
        this.collectorProperties = collectorProperties;
        this.connectionManager = connectionManager;
        this.configManager = configManager;
        this.dataQualityProcessor = dataQualityProcessor;
        this.exceptionReporter = exceptionReporterProvider.getIfAvailable();
        this.telemetryIngressService = telemetryIngressServiceProvider.getIfAvailable();
    }
protected volatile boolean connected = false;
    protected volatile String connectionStatus = "DISCONNECTED";
    protected volatile String lastError;
    protected volatile long lastConnectTime;
    protected volatile long lastDisconnectTime;
    protected volatile long lastActivityTime;
    protected volatile long runtimeGeneration;
    protected volatile long runtimeConfigVersion;

    @Override
    public void setRuntimeGeneration(long generation) {
        this.runtimeGeneration = generation;
    }

    @Override
    public void setRuntimeConfigurationVersion(long version) {
        this.runtimeConfigVersion = version;
    }


    // 统计信息
    protected AtomicLong totalReadCount = new AtomicLong(0);
    protected AtomicLong totalWriteCount = new AtomicLong(0);
    protected AtomicLong totalErrorCount = new AtomicLong(0);
    protected AtomicLong totalBytesRead = new AtomicLong(0);
    protected AtomicLong totalBytesWrite = new AtomicLong(0);
    protected AtomicLong totalReadTime = new AtomicLong(0);
    protected AtomicLong totalWriteTime = new AtomicLong(0);

    // 处理结果
    protected final Map<String, ProcessResult> lastProcessResults = new ConcurrentHashMap<>();
    private final ThreadLocal<Map<String, ProcessResult>> invocationProcessResults = new ThreadLocal<>();
    private final ThreadLocal<Long> invocationConfigVersion = new ThreadLocal<>();
    private final CollectorValueConverter valueConverter = new CollectorValueConverter();
    private final CollectorTelemetryMetadataEnricher telemetryMetadataEnricher = new CollectorTelemetryMetadataEnricher();

    // 订阅的点位
    protected final Set<String> subscribedPointsSet = ConcurrentHashMap.newKeySet();

    // 使用Map存储订阅的点位对象，而不是Set只存ID
    protected final Map<String, DataPoint> subscribedPointMap = new ConcurrentHashMap<>();
    private volatile SubscriptionRuntimeMode requestedSubscriptionMode = SubscriptionRuntimeMode.DISABLED;
    private volatile SubscriptionRuntimeMode actualSubscriptionMode = SubscriptionRuntimeMode.DISABLED;
    private volatile String subscriptionDegradedReason;
    private volatile int subscriptionFallbackPointCount;

    /**
     * 处理组件生命周期。
     */
    @Override
    public void init(DeviceInfo deviceInfo) throws CollectorException {
        this.deviceInfo = deviceInfo;
        this.runtimeConfigVersion = configManager != null
                ? configManager.getDeviceConfigVersion(deviceInfo.getDeviceId()) : 0L;

        log.info("采集器初始化完成: {} [{}]", deviceInfo.getDeviceName(), getCollectorType());
    }

    /**
     * 处理连接生命周期。
     */
    @Override
    public void connect() throws CollectorException {
        if (isConnected()) {
            log.warn("采集器已连接: {}", deviceInfo.getDeviceId());
            return;
        }

        try {
            log.info("开始连接设备:  {}", deviceInfo.getDeviceId());
            if (acquisitionRuntimeTracker != null) {
                acquisitionRuntimeTracker.resetProtocolReady(deviceInfo.getDeviceId(), runtimeGeneration);
            }
            connectionStatus = "CONNECTING";

            // 执行实际连接逻辑
            doConnect();

            connected = true;
            connectionStatus = "CONNECTED";
            lastConnectTime = System.currentTimeMillis();
            lastActivityTime = System.currentTimeMillis();

            log.info("设备连接成功: {}", deviceInfo.getDeviceId());
        } catch (Exception e) {
            connected = false;
            connectionStatus = "ERROR";
            lastError = e.getMessage();
            totalErrorCount.incrementAndGet();
            log.error("设备连接失败: {}", deviceInfo.getDeviceId(), e);
            recordException(e, null);
            throw new CollectorException("设备连接失败", deviceInfo.getDeviceId(), null, DataQuality.DEVICE_ERROR);
        }
    }

    /**
     * 处理连接生命周期。
     */
    @Override
    public void disconnect() throws CollectorException {
        if (!isConnected()) {
            log.warn("采集器已断开: {}", deviceInfo.getDeviceId());
            return;
        }

        try {
            log.info("开始断开设备: {}", deviceInfo.getDeviceId());

            Exception unsubscribeFailure = null;
            try {
                // 取消所有订阅
                unsubscribe(new ArrayList<>());
            } catch (Exception e) {
                unsubscribeFailure = e;
                log.warn("断开前取消订阅失败, 设备={}", deviceInfo.getDeviceId(), e);
            }

            // 执行实际断开逻辑
            doDisconnect();

            connected = false;
            connectionStatus = "DISCONNECTED";
            lastDisconnectTime = System.currentTimeMillis();
            subscribedPointMap.clear();
            subscribedPointsSet.clear();

            if (unsubscribeFailure != null) {
                lastError = unsubscribeFailure.getMessage();
            }

            log.info("设备断开成功: {}", deviceInfo.getDeviceId());
        } catch (Exception e) {
            connectionStatus = "ERROR";
            lastError = e.getMessage();
            totalErrorCount.incrementAndGet();
            log.error("设备断开失败: {}", deviceInfo.getDeviceId(), e);
            recordException(e, null);
            throw new CollectorException("设备断开失败", deviceInfo.getDeviceId(), null, DataQuality.DEVICE_ERROR);
        }
    }
    /**
     * 查询并返回业务数据。
     */
    @Override
    public Object readPoint(DataPoint point) throws CollectorException {
        resetInvocationProcessResults();
        long generation = runtimeGeneration;
        long version = invocationConfigVersion.get();
        long startTime = System.currentTimeMillis();
        checkReadConnection(Collections.singletonList(point), startTime, generation, version);
        try {
            log.debug("读取 点位 {}.{}", deviceInfo.getDeviceId(), point.getPointName());

            ProcessResult processResult = processRead(point, doReadPoint(point), startTime, generation, version);
            invocationProcessResults.set(Map.of(point.getPointId(), processResult.snapshot()));

            if (!processResult.isSuccess()) {
                log.warn("数据质量检查失败 {}.{}, 原因:{}",
                        deviceInfo.getDeviceId(), point.getPointName(), processResult.getMessage());
            }

            totalReadCount.incrementAndGet();
            totalReadTime.addAndGet(System.currentTimeMillis() - startTime);
            lastActivityTime = System.currentTimeMillis();

            Object finalValue = processResult.getFinalValue();
            log.debug("点位 读取 成功 {}.{} = {}",
                    deviceInfo.getDeviceId(), point.getPointName(), finalValue);

            return finalValue;
        } catch (Exception e) {
            invocationProcessResults.remove();
            interruptRead(point, startTime, generation, version);
            totalErrorCount.incrementAndGet();
            lastError = e.getMessage();
            log.error("点位 读取 失败 {}.{}", deviceInfo.getDeviceId(), point.getPointName(), e);
            recordException(e, point);
            throw new CollectorException("点位读取失败", deviceInfo.getDeviceId(),
                    point.getPointId(), DataQuality.DEVICE_ERROR);
        } finally {
            finishInvocationProcessResults();
        }
    }


/**
 * 查询并返回业务数据。
 */
@Override
    public Map<String, Object> readPoints(List<DataPoint> points) throws CollectorException {
        resetInvocationProcessResults();
        long generation = runtimeGeneration;
        long version = invocationConfigVersion.get();
        long startTime = System.currentTimeMillis();
        checkReadConnection(points, startTime, generation, version);
        Map<String, Object> results = new HashMap<>();
        Map<String, ProcessResult> batchProcessResults = new LinkedHashMap<>();

        try {
            log.debug("批量 读取 点位:{}, 数量:{}", deviceInfo.getDeviceId(), points.size());

            // 1. 提前过滤：移除无效的数据点
            List<DataPoint> validPoints = points.stream()
                    .filter(point -> point != null && point.isEnabled())
                    .collect(Collectors.toList());

            if (validPoints.isEmpty()) {
                log.debug("没有有效点位需要读取: {}", deviceInfo.getDeviceId());
                invocationProcessResults.set(Map.of());
                return results;
            }

            // 2. 批量读取原始数据
            Map<String, Object> rawValues = doReadPoints(validPoints);

            // 3. 逐点处理数据转换和质量检查。不要用 Stream 收集 null 值，避免单点失败拖垮整批。
            for (DataPoint point : validPoints) {
                String pointId = point.getPointId();
                try {
                    if (rawValues == null || !rawValues.containsKey(pointId)) {
                        interruptRead(point, startTime, generation, version);
                        continue;
                    }
                    Object rawValue = rawValues.get(pointId);

                    if (rawValue == null) {
                        interruptRead(point, startTime, generation, version);
                        results.put(pointId, null);
                        continue;
                    }

                    ProcessResult processResult = processRead(point, rawValue, startTime, generation, version);
                    batchProcessResults.put(pointId, processResult.snapshot());

                    if (!processResult.isSuccess()) {
                        log.warn("数据质量检查失败 {}.{}, 原因:{}",
                                deviceInfo.getDeviceId(), point.getPointName(), processResult.getMessage());
                    }

                    results.put(pointId, processResult.getFinalValue());
                } catch (Exception e) {
                    interruptRead(point, startTime, generation, version);
                    log.error("处理点位数据失败: {}.{}", deviceInfo.getDeviceId(), point.getPointName(), e);
                    recordException(e, point);
                    results.put(pointId, null);
                }
            }

            totalReadCount.addAndGet(validPoints.size());
            totalReadTime.addAndGet(System.currentTimeMillis() - startTime);
            lastActivityTime = System.currentTimeMillis();

            log.debug("批量点位读取成功: {}, 数量: {}, 值：{}", deviceInfo.getDeviceId(), validPoints.size());

            invocationProcessResults.set(Collections.unmodifiableMap(new LinkedHashMap<>(batchProcessResults)));
            return results;
        } catch (Exception e) {
            invocationProcessResults.remove();
            if (points != null) {
                for (DataPoint point : points) {
                    if (point != null && !results.containsKey(point.getPointId())) {
                        interruptRead(point, startTime, generation, version);
                    }
                }
            }
            totalErrorCount.incrementAndGet();
            lastError = e.getMessage();
            log.error("批量点位读取失败: {}", deviceInfo.getDeviceId(), e);
            recordException(e, null);
            throw new CollectorException("批量点位读取失败", deviceInfo.getDeviceId(), null, e);
        } finally {
            finishInvocationProcessResults();
        }
    }

    /** 同一协议观测的值、质量和时间必须一起交接，不能在转换后重新查询可变缓存。 */
    protected interface ReadSample {
        Object value();
        int quality();
        long collectTime();
        TimeSource timeSource();
        String source();
    }

    private ProcessResult processRead(DataPoint point, Object reading, long startedAt, long generation, long version) {
        ReadSample sample = reading instanceof ReadSample observation ? observation : null;
        Object raw = sample == null ? reading : sample.value();
        Object converted = convertData(point, raw);
        long at = sample == null ? readSampleAt(point, startedAt) : sample.collectTime();
        String source = sample == null ? readSampleSource(point) : sample.source();
        int quality = sample == null ? DataQuality.GOOD.getCode() : sample.quality();
        ProcessContext context = DataQualityProcessor.sampleContext(deviceInfo.getDeviceId(), generation, version, at, quality);
        context.addAttribute(ProcessResultMetadataKeys.SOURCE, source);
        ProcessResult result = dataQualityProcessor.process(context, point, converted);
        enrichTelemetryMetadata(result, raw, converted, at, source);
        if (sample != null) {
            result.addMetadata(ProcessResultMetadataKeys.CONFIG_VERSION, version);
            result.setQuality(Math.min(result.getQuality(), quality));
            result.addMetadata(ProcessResultMetadataKeys.COLLECT_TIME_SOURCE, sample.timeSource().name());
        }
        lastProcessResults.put(point.getPointId(), result);
        return result;
    }

    /** 连接检查失败也属于缺读，保留原连接异常，不包装成协议读取异常。 */
    private void checkReadConnection(List<DataPoint> points, long at, long generation, long version) {
        try {
            checkConnection();
        } catch (RuntimeException failure) {
            clearInvocationProcessResults();
            if (points != null) {
                for (DataPoint point : points) interruptRead(point, at, generation, version);
            }
            throw failure;
        }
    }

    private void interruptRead(DataPoint point, long at, long generation, long version) {
        if (point == null || !point.isEnabled() || "W".equalsIgnoreCase(point.getReadWrite())
                || dataQualityProcessor == null || deviceInfo == null) return;
        dataQualityProcessor.interruptRead(deviceInfo.getDeviceId(), point, generation, version, at);
    }


/**
 * 写入或持久化业务数据。
 */
@Override
    public boolean writePoint(DataPoint point, Object value) throws CollectorException {
        checkConnection();

        long startTime = System.currentTimeMillis();
        try {
            log.debug("写入点位: {}.{} = {}", deviceInfo.getDeviceId(), point.getPointName(), value);

            // 验证写入权限
            if (!"W".equals(point.getReadWrite()) && !"RW".equals(point.getReadWrite())) {
                throw new CollectorException("点位没有写入权限", deviceInfo.getDeviceId(),
                        point.getPointId(), DataQuality.CONFIG_ERROR);
            }

            // 数据质量检查
            ProcessContext context = new ProcessContext();
            context.addAttribute(CommonMapKeys.DEVICE_ID, deviceInfo.getDeviceId());
            ProcessResult processResult = dataQualityProcessor.process(context, point, value);

            // 如果数据无效，不允许写入
            if (!processResult.isSuccess()) {
                throw new CollectorException("数据质量检查失败: " + processResult.getMessage(), 
                        deviceInfo.getDeviceId(), point.getPointId(), DataQuality.VALUE_INVALID);
            }

            // 数据转换（反向）
            Object rawValue = convertDataForWrite(point, value);

            // 执行实际写入逻辑
            boolean result = doWritePoint(point, rawValue);

            // 更新统计
            totalWriteCount.incrementAndGet();
            totalWriteTime.addAndGet(System.currentTimeMillis() - startTime);
            lastActivityTime = System.currentTimeMillis();

            log.debug("点位写入成功: {}.{}", deviceInfo.getDeviceId(), point.getPointName());

            return result;
        } catch (Exception e) {
            totalErrorCount.incrementAndGet();
            recordOperationFailure(e, point);
            log.error("点位写入失败: {}.{}", deviceInfo.getDeviceId(), point.getPointName(), e);
            throw new CollectorException("点位写入失败", deviceInfo.getDeviceId(),
                    point.getPointId(), DataQuality.DEVICE_ERROR);
        }
    }

    /**
     * 写入或持久化业务数据。
     */
    @Override
    public Map<String, Boolean> writePoints(Map<DataPoint, Object> points) throws CollectorException {
        checkConnection();

        long startTime = System.currentTimeMillis();
        Map<String, Boolean> results = new HashMap<>();

        try {
            log.debug("批量写入点位: {}, 数量: {}", deviceInfo.getDeviceId(), points.size());

            Map<DataPoint, Object> rawValues = new HashMap<>();

            // 数据验证和转换
            for (Map.Entry<DataPoint, Object> entry : points.entrySet()) {
                DataPoint point = entry.getKey();
                Object value = entry.getValue();

                // 验证写入权限
                if (!"W".equals(point.getReadWrite()) && !"RW".equals(point.getReadWrite())) {
                    results.put(point.getPointId(), false);
                    continue;
                }

                // 数据质量检查
                ProcessContext context = new ProcessContext();
                context.addAttribute(CommonMapKeys.DEVICE_ID, deviceInfo.getDeviceId());
                ProcessResult processResult = dataQualityProcessor.process(context, point, value);

                // 如果数据无效，不允许写入
                if (!processResult.isSuccess()) {
                    log.warn("数据质量检查失败，不允许写入: {}.{}, 原因: {}",
                            deviceInfo.getDeviceId(), point.getPointName(), processResult.getMessage());
                    results.put(point.getPointId(), false);
                    continue;
                }

                // 数据转换（反向）
                Object rawValue = convertDataForWrite(point, value);
                rawValues.put(point, rawValue);
                results.put(point.getPointId(), true);
            }

            // 执行实际批量写入逻辑
            Map<String, Boolean> writeResults = doWritePoints(rawValues);
            results.putAll(writeResults);

            // 更新统计
            totalWriteCount.addAndGet(points.size());
            totalWriteTime.addAndGet(System.currentTimeMillis() - startTime);
            lastActivityTime = System.currentTimeMillis();

            log.debug("批量点位写入成功: {}, 数量: {}", deviceInfo.getDeviceId(), points.size());

            return results;
        } catch (Exception e) {
            totalErrorCount.incrementAndGet();
            recordOperationFailure(e, null);
            log.error("批量点位写入失败: {}", deviceInfo.getDeviceId(), e);
            throw new CollectorException("批量点位写入失败", deviceInfo.getDeviceId(),
                    null, DataQuality.DEVICE_ERROR);
        }
    }


    /**
     * 维护注册或订阅关系。
     */
    @Override
    public void subscribe(List<DataPoint> points) throws CollectorException {
        checkConnection();

        try {
            log.debug("订阅点位: {}, 数量: {}", deviceInfo.getDeviceId(), points.size());
            requestedSubscriptionMode = SubscriptionRuntimeMode.SUBSCRIPTION;

            try {
                doSubscribe(points);
                actualSubscriptionMode = SubscriptionRuntimeMode.SUBSCRIPTION;
                subscriptionDegradedReason = null;
                subscriptionFallbackPointCount = 0;
            } catch (UnsupportedOperationException exception) {
                if (resolveSubscriptionFallbackStrategy() != SubscriptionFallbackStrategy.FALLBACK_TO_POLLING) {
                    throw exception;
                }
                actualSubscriptionMode = SubscriptionRuntimeMode.POLLING;
                subscriptionDegradedReason = exception.getMessage();
                subscriptionFallbackPointCount = points.size();
                log.warn("设备订阅已降级为轮询: 设备={}, 点位数量={}, 原因={}",
                        deviceInfo.getDeviceId(), points.size(), exception.getMessage());
                return;
            }

            // 记录订阅的点位
            for (DataPoint point : points) {
                if (point == null) {
                    continue;
                }
                subscribedPointMap.put(point.getPointId(), point);
                subscribedPointsSet.add(point.getPointId());
            }

            log.info("点位订阅成功: {}, 数量: {}", deviceInfo.getDeviceId(), points.size());
        } catch (Exception e) {
            totalErrorCount.incrementAndGet();
            lastError = e.getMessage();
            log.error("点位订阅失败: {}", deviceInfo.getDeviceId(), e);
            recordException(e, null);
            throw new CollectorException("点位订阅失败", deviceInfo.getDeviceId(),
                    null, DataQuality.DEVICE_ERROR);
        }
    }

    /**
     * 维护注册或订阅关系。
     */
    @Override
    public void unsubscribe(List<DataPoint> points) throws CollectorException {
        if (!isConnected()) {
            return;
        }

        try {
            if (points.isEmpty()) {
                // 取消所有订阅
                log.debug("取消所有订阅: {}", deviceInfo.getDeviceId());

                // 获取所有订阅的点位对象
                List<DataPoint> allSubscribedPoints = new ArrayList<>(subscribedPointMap.values());
                if (!allSubscribedPoints.isEmpty()) {
                    doUnsubscribe(allSubscribedPoints);
                }
                subscribedPointMap.clear();
                subscribedPointsSet.clear();

                log.info("所有点位取消订阅成功: {}", deviceInfo.getDeviceId());
            } else {
                log.debug("取消订阅点位: {}, 数量: {}", deviceInfo.getDeviceId(), points.size());

                // 执行实际取消订阅逻辑
                doUnsubscribe(points);

                // 移除订阅的点位
                for (DataPoint point : points) {
                    if (point == null) {
                        continue;
                    }
                    subscribedPointMap.remove(point.getPointId());
                    subscribedPointsSet.remove(point.getPointId());
                }

                log.info("点位取消订阅成功: {}, 数量: {}", deviceInfo.getDeviceId(), points.size());
            }
        } catch (Exception e) {
            totalErrorCount.incrementAndGet();
            lastError = e.getMessage();
            log.error("点位取消订阅失败: {}", deviceInfo.getDeviceId(), e);
            recordException(e, null);
            throw new CollectorException("点位取消订阅失败", deviceInfo.getDeviceId(),
                    null, DataQuality.DEVICE_ERROR);
        }
    }

    @Override
    public Map<String, Object> getDeviceStatus() throws CollectorException {
        try {
            Map<String, Object> status = new HashMap<>();
            status.put(CommonMapKeys.DEVICE_ID, deviceInfo.getDeviceId());
            status.put("deviceName", deviceInfo.getDeviceName());
            status.put(CommonMapKeys.CONNECTED, connected);
            status.put(CommonMapKeys.CONNECTION_STATUS, connectionStatus);
            status.put("lastConnectTime", lastConnectTime);
            status.put(CommonMapKeys.LAST_ACTIVITY_TIME, lastActivityTime);
            status.put(CommonMapKeys.SUBSCRIBED_POINTS, subscribedPointMap.size());
            status.put("requestedSubscriptionMode", requestedSubscriptionMode.name());
            status.put("actualSubscriptionMode", actualSubscriptionMode.name());
            status.put("subscriptionDegradedReason", subscriptionDegradedReason);
            status.put("subscriptionFallbackPointCount", subscriptionFallbackPointCount);
            status.put(CommonMapKeys.TOTAL_READ_COUNT, totalReadCount.get());
            status.put(CommonMapKeys.TOTAL_WRITE_COUNT, totalWriteCount.get());
            status.put(CommonMapKeys.TOTAL_ERROR_COUNT, totalErrorCount.get());

            // 获取设备特定状态
            Map<String, Object> deviceSpecificStatus = doGetDeviceStatus();
            if (deviceSpecificStatus != null) {
                status.putAll(deviceSpecificStatus);
            }

            return status;
        } catch (Exception e) {
            log.error("获取设备状态失败 {}", deviceInfo.getDeviceId(), e);
            throw new CollectorException("获取设备状态失败", deviceInfo.getDeviceId(),
                    null, DataQuality.DEVICE_ERROR);
        }
    }

    /**
     * 处理当前业务流程。
     */
    @Override
    public Object executeCommand(String command, Map<String, Object> params) throws CollectorException {
        checkConnection();

        try {
            log.debug("执行设备命令: {}, 命令: {}", deviceInfo.getDeviceId(), command);

            // 执行实际命令
            Map<String, Object> commandParams = params != null ? params : Collections.emptyMap();
            int slaveId = resolveIntParameter(commandParams.get("slaveId"), 1, "slaveId");
            Object result = doExecuteCommand(slaveId, command, commandParams);

            lastActivityTime = System.currentTimeMillis();

            log.debug("设备命令执行成功: {}, 命令: {}", deviceInfo.getDeviceId(), command);

            return result;
        } catch (Exception e) {
            totalErrorCount.incrementAndGet();
            recordOperationFailure(e, null);
            log.error("设备命令执行失败: {}, 命令: {}", deviceInfo.getDeviceId(), command, e);
            throw new CollectorException("设备命令执行失败", deviceInfo.getDeviceId(),
                    null, DataQuality.DEVICE_ERROR);
        }
    }

    @Override
    public boolean isConnected() {
        return connected;
    }

    @Override
    public String getConnectionStatus() {
        return connectionStatus;
    }

    @Override
    public String getLastError() {
        return lastError;
    }

    @Override
    public Map<String, Object> getStatistics() {
        Map<String, Object> stats = new HashMap<>();
        stats.put(CommonMapKeys.TOTAL_READ_COUNT, totalReadCount.get());
        stats.put(CommonMapKeys.TOTAL_WRITE_COUNT, totalWriteCount.get());
        stats.put(CommonMapKeys.TOTAL_ERROR_COUNT, totalErrorCount.get());
        stats.put("totalBytesRead", totalBytesRead.get());
        stats.put("totalBytesWrite", totalBytesWrite.get());

        long avgReadTime = totalReadCount.get() > 0 ?
                totalReadTime.get() / totalReadCount.get() : 0;
        long avgWriteTime = totalWriteCount.get() > 0 ?
                totalWriteTime.get() / totalWriteCount.get() : 0;

        stats.put("averageReadTime", avgReadTime);
        stats.put("averageWriteTime", avgWriteTime);
        stats.put(CommonMapKeys.LAST_ACTIVITY_TIME, lastActivityTime);
        stats.put("connectionDuration", connected ? System.currentTimeMillis() - lastConnectTime : 0);
        stats.put(CommonMapKeys.SUBSCRIBED_POINTS, subscribedPointMap.size());

        return stats;
    }

    /**
     * 记录或统计业务状态。
     */
    @Override
    public void resetStatistics() {
        totalReadCount.set(0);
        totalWriteCount.set(0);
        totalErrorCount.set(0);
        totalBytesRead.set(0);
        totalBytesWrite.set(0);
        totalReadTime.set(0);
        totalWriteTime.set(0);
    }

    /**
     * 处理组件生命周期。
     */
    @Override
    public void destroy() {
        try {
            disconnect();
            log.info("采集器销毁完成: {}", deviceInfo.getDeviceId());
        } catch (Exception e) {
            log.error("采集器销毁失败: {}", deviceInfo.getDeviceId(), e);
        }
    }
    /**
     * 执行当前业务逻辑。
     */
    @Override
    public void rebuildReadPlans(String deviceId, List<DataPoint> points){
        try {
            buildReadPlans(deviceId,points);
            log.info("执行计划准备完成: {}", deviceId);
        } catch (Exception e) {
            log.error("执行计划准备失败: {}", deviceId, e);
        }
    }

    // =============== 抽象方法 ===============

    /**
     * 执行当前业务逻辑。
     */
    protected abstract void doConnect() throws Exception;
    /**
     * 执行当前业务逻辑。
     */
    protected abstract void doDisconnect() throws Exception;
    /**
     * 执行当前业务逻辑。
     */
    protected abstract Object doReadPoint(DataPoint point) throws Exception;
    /**
     * 执行当前业务逻辑。
     */
    protected abstract Map<String, Object> doReadPoints(List<DataPoint> points) throws Exception;
    /**
     * 执行当前业务逻辑。
     */
    protected abstract boolean doWritePoint(DataPoint point, Object value) throws Exception;
    /**
     * 执行当前业务逻辑。
     */
    protected abstract Map<String, Boolean> doWritePoints(Map<DataPoint, Object> points) throws Exception;
    /**
     * 执行当前业务逻辑。
     */
    protected abstract void doSubscribe(List<DataPoint> points) throws Exception;
    /**
     * 执行当前业务逻辑。
     */
    protected abstract void doUnsubscribe(List<DataPoint> points) throws Exception;
    /**
     * 执行当前业务逻辑。
     */
    protected abstract Map<String, Object> doGetDeviceStatus() throws Exception;
    /**
     * 执行当前业务逻辑。
     */
    protected abstract Object doExecuteCommand(int unitId,String command, Map<String, Object> params) throws Exception;
    /**
     * 创建并返回业务对象。
     */
    protected abstract void buildReadPlans(String deviceId, List<DataPoint> points) throws Exception;

    // =============== 辅助方法 ===============

    /**
     * 检查连接状态
     */
    protected void checkConnection() {
        if (!isConnected()) {
            throw new IllegalStateException("设备未连接 " + deviceInfo.getDeviceId());
        }
    }

    /**
     * 数据转换
     */
    protected Object convertData(DataPoint point, Object rawValue) {
        // 在统一转换器调用处计时，避免依赖对受保护方法或同类调用的代理拦截。
        var observation = acquisitionRuntimeTracker == null || deviceInfo == null ? null
                : acquisitionRuntimeTracker.beginStage(deviceInfo.getDeviceId(), runtimeGeneration,
                        AcquisitionDiagnostics.Stage.CONVERT);
        if (observation == null) return valueConverter.convertData(point, rawValue);
        long start = System.nanoTime();
        AcquisitionDiagnostics.Outcome status = AcquisitionDiagnostics.Outcome.FAILED;
        try {
            Object result = valueConverter.convertData(point, rawValue);
            if (result != null) status = AcquisitionDiagnostics.Outcome.COMPLETED;
            return result;
        } finally {
            observation.finish(status, System.nanoTime() - start, -1L);
        }
    }

    /**
     * 写入数据转换
     */
    protected Object convertDataForWrite(DataPoint point, Object value) {
        return valueConverter.convertDataForWrite(point, value);
    }

    /**
     * 数据验证
     */
    protected void validateData(DataPoint point, Object value) {
        valueConverter.validateData(point, value);
    }
    
    public ProcessResult getLatestProcessResult(String pointId) {
        return pointId == null ? null : lastProcessResults.get(pointId);
    }

    /** 默认采用本轮采集端的读取起点；协议可提供更早的原始观测时间。 */
    protected long readSampleAt(DataPoint point, long requestedAt) {
        return requestedAt;
    }

    protected String readSampleSource(DataPoint point) {
        return "POLLING";
    }

    protected void resetInvocationProcessResults() {
        invocationProcessResults.remove();
        invocationConfigVersion.set(runtimeConfigVersion);
    }

    /** 异常或取消时清除本线程的调用结果和配置版本，不保留上一轮数据。 */
    protected void clearInvocationProcessResults() {
        invocationProcessResults.remove();
        invocationConfigVersion.remove();
    }

    /** 读取结束后释放调用版本；成功结果留给同线程缓存切面消费。 */
    protected void finishInvocationProcessResults() {
        invocationConfigVersion.remove();
    }

    /** 自定义协议读取共用交接契约，不再次转换或覆盖质量处理器的判断。 */
    protected ProcessResult completeReadProcessResult(DataPoint point, ProcessResult result,
                                                       Object rawValue, long requestedAt) {
        ProcessResult snapshot = result.snapshot();
        snapshot.setRawValue(rawValue);
        enrichTelemetryMetadata(snapshot, rawValue, result.getProcessedValue(),
                readSampleAt(point, requestedAt), readSampleSource(point));
        lastProcessResults.put(point.getPointId(), snapshot);
        return snapshot.snapshot();
    }

    /** 在发送协议请求前核对点位归属，设备和点位的独立身份不能被地址替代。 */
    protected void validateReadPointOwnership(DataPoint point) {
        if (point == null || point.getPointId() == null || point.getPointId().isBlank()) {
            throw new IllegalArgumentException("读取点位缺少 pointId");
        }
        if (deviceInfo == null || !Objects.equals(deviceInfo.getDeviceId(), point.getDeviceId())) {
            throw new IllegalArgumentException("读取点位不属于当前设备");
        }
    }

    /** 部分批读失败保留异常类别，不能以缺值或旧缓存冒充本轮成功。 */
    protected ProcessResult failedProtocolReadResult(Throwable failure) {
        DataQuality quality = DataQuality.VALUE_INVALID;
        String errorCode = "PROTOCOL_READ_ERROR";
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.net.SocketTimeoutException
                    || cause instanceof java.util.concurrent.TimeoutException) {
                quality = DataQuality.TIMEOUT;
                errorCode = "TIMEOUT";
                break;
            }
            if (cause instanceof java.io.IOException) {
                quality = DataQuality.DEVICE_ERROR;
                errorCode = "COMMUNICATION_ERROR";
            }
        }
        ProcessResult result = ProcessResult.error(null, "本轮协议读取失败: " + errorCode, quality);
        result.setErrorCode(errorCode);
        return result;
    }

    protected void addInvocationProcessResult(String pointId, ProcessResult result) {
        Map<String, ProcessResult> copy = new LinkedHashMap<>();
        Map<String, ProcessResult> previous = invocationProcessResults.get();
        if (previous != null) copy.putAll(previous);
        copy.put(pointId, result.snapshot());
        invocationProcessResults.set(Collections.unmodifiableMap(copy));
    }

    protected void setInvocationProcessResults(Map<String, ProcessResult> results) {
        invocationProcessResults.set(Collections.unmodifiableMap(new LinkedHashMap<>(results)));
    }

    /** 返回缓存只保留源时间与质量，不能制造一次新的协议观察。 */
    protected ProcessResult cachedReadResult(DataPoint point, ProcessResult previous) {
        ProcessResult result = previous != null ? previous.snapshot()
                : ProcessResult.error(null, "订阅尚未收到有效样本");
        result.addMetadata(com.wangbin.collector.core.processor.ProcessResultMetadataKeys.SOURCE, "CACHE_READ");
        return result;
    }

    /** 保留协议数组形态，但逐元素执行公共质量处理，不能把非空容器直接当作 GOOD。 */
    protected ProcessResult processArrayQuality(DataPoint point, Object rawValue, int expectedSize) {
        List<?> elements;
        if (rawValue instanceof Collection<?> collection) {
            elements = new ArrayList<>(collection);
        } else if (rawValue != null && rawValue.getClass().isArray()) {
            int length = java.lang.reflect.Array.getLength(rawValue);
            List<Object> copy = new ArrayList<>(length);
            for (int index = 0; index < length; index++) copy.add(java.lang.reflect.Array.get(rawValue, index));
            elements = copy;
        } else {
            return ProcessResult.error(rawValue, "数组点位未返回数组", DataQuality.VALUE_INVALID);
        }
        if (elements.isEmpty() || elements.size() != expectedSize) {
            return ProcessResult.error(rawValue, "数组点位返回长度与配置不符", DataQuality.VALUE_INVALID);
        }
        if (dataQualityProcessor == null) {
            return ProcessResult.error(rawValue, "数组质量处理组件未初始化", DataQuality.PROCESS_ERROR);
        }
        int quality = 100;
        for (Object element : elements) {
            if (element instanceof Number number && !Double.isFinite(number.doubleValue())) {
                return ProcessResult.error(rawValue, "数组包含非有限数值", DataQuality.VALUE_INVALID);
            }
            ProcessContext context = new ProcessContext();
            context.addAttribute(CommonMapKeys.DEVICE_ID, deviceInfo.getDeviceId());
            ProcessResult assessed = dataQualityProcessor.process(context, point, element);
            if (!assessed.isSuccess() || assessed.getQuality() < 0 || assessed.getQuality() > 100) {
                ProcessResult failed = assessed.snapshot();
                failed.setRawValue(rawValue);
                failed.setProcessedValue(rawValue);
                return failed;
            }
            quality = Math.min(quality, assessed.getQuality());
        }
        ProcessResult result = ProcessResult.success(rawValue, rawValue, "数组各元素质量处理完成");
        result.setQuality(quality);
        return result;
    }

    public Map<String, ProcessResult> takeInvocationProcessResults() {
        Map<String, ProcessResult> snapshot = invocationProcessResults.get();
        invocationProcessResults.remove();
        return snapshot == null ? Map.of() : snapshot;
    }

    /**
     * 执行当前业务逻辑。
     */
    protected ProcessResult ingestPushedValue(DataPoint point, Object rawValue) {
        if (point == null) {
            return null;
        }

        String resolvedDeviceId = deviceInfo == null ? null : deviceInfo.getDeviceId();
        if (resolvedDeviceId == null || !resolvedDeviceId.equals(point.getDeviceId())) return null;
        long generation = runtimeGeneration;
        long version = runtimeConfigVersion;
        long collectTime = System.currentTimeMillis();

        try {
            Object processedValue = convertData(point, rawValue);

            ProcessContext context = DataQualityProcessor.sampleContext(resolvedDeviceId, generation, version,
                    collectTime, DataQuality.GOOD.getCode());
            ProcessResult processResult = dataQualityProcessor.process(context, point, processedValue);
            if (processResult.isSkipped() && processResult.getQuality() < 0) return processResult;
            enrichTelemetryMetadata(processResult, rawValue, processedValue, collectTime, "PUSH");
            processResult.addMetadata(ProcessResultMetadataKeys.CONFIG_VERSION, version);
            lastProcessResults.put(point.getPointId(), processResult);

            if (!processResult.isSuccess()) {
                log.warn("推送数据质量检查失败 {}.{}, 原因:{}",
                        resolvedDeviceId, point.getPointName(), processResult.getMessage());
            }

            if (telemetryIngressService != null) {
                telemetryIngressService.append(resolvedDeviceId, point, processResult, generation);
            }
            // 推送入口成功不代表核心处理完成；活动事实由实时阶段提交成功后统一记录。
            lastActivityTime = System.currentTimeMillis();
            return processResult;
        } catch (Exception e) {
            totalErrorCount.incrementAndGet();
            lastError = e.getMessage();
            recordException(e, point);

            ProcessResult error = ProcessResult.error(rawValue,
                    "pushed telemetry process failed: " + e.getMessage(),
                    DataQuality.PROCESS_ERROR);
            enrichTelemetryMetadata(error, rawValue, null, collectTime, "PUSH");
            error.addMetadata(ProcessResultMetadataKeys.CONFIG_VERSION, version);
            lastProcessResults.put(point.getPointId(), error);
            if (telemetryIngressService != null) {
                telemetryIngressService.append(resolvedDeviceId, point, error, generation);
            }
            return error;
        }
    }

    /**
     * 执行当前业务逻辑。
     */
    protected void enrichTelemetryMetadata(ProcessResult result,
                                           Object rawValue,
                                           Object processedValue,
                                           long collectTime,
                                           String source) {
        // 已带时间的协议快照不改写来源，尤其不能把旧订阅缓存标记成本次轮询。
        boolean supplied = result != null && result.getMetadata() != null
                && result.getMetadata(ProcessResultMetadataKeys.COLLECT_TIME) != null;
        telemetryMetadataEnricher.enrich(result, rawValue, processedValue, collectTime, source);
        if (!supplied && collectTime > 0L && result != null && result.getMetadata() != null) {
            TimeSource basis = "POLLING".equals(source) ? TimeSource.COLLECTOR_READ
                    : "PUSH".equals(source) ? TimeSource.COLLECTOR_PUSH : TimeSource.COLLECTION_METADATA;
            result.addMetadata(ProcessResultMetadataKeys.COLLECT_TIME_SOURCE, basis.name());
        }
        Long version = "POLLING".equals(source) ? invocationConfigVersion.get() : null;
        if (version == null) version = runtimeConfigVersion;
        if (version != null) result.addMetadata(
                com.wangbin.collector.core.processor.ProcessResultMetadataKeys.CONFIG_VERSION, version);
    }

    /** 累计失败由模板保留；有会话身份的协议可原子约束当前错误及外部异常副作用。 */
    protected void recordOperationFailure(Throwable throwable, DataPoint point) {
        lastError = throwable.getMessage();
        recordException(throwable, point);
    }

    /**
     * 异常监控扩展钩子。
     */
    protected void recordException(Throwable throwable, DataPoint point) {
        if (exceptionReporter == null) {
            return;
        }
        String deviceId = deviceInfo != null ? deviceInfo.getDeviceId() : null;
        String pointId = point != null ? point.getPointId() : null;
        exceptionReporter.record(throwable, deviceId, pointId);
    }

    protected DeviceContext getDeviceContextSnapshot() {
        if (configManager == null || deviceInfo == null) {
            return null;
        }
        return configManager.getDeviceContext(deviceInfo.getDeviceId());
    }

    protected DeviceConnection getConnectionConfigSnapshot() {
        DeviceContext context = getDeviceContextSnapshot();
        return context != null ? context.copyConnectionConfig() : null;
    }

    protected DeviceConnection getCurrentConnectionConfig() {
        DeviceContext context = getDeviceContextSnapshot();
        return context != null ? context.getConnectionConfig() : null;
    }

    /**
     * 解析或转换业务数据。
     */
    protected SubscriptionFallbackStrategy resolveSubscriptionFallbackStrategy() {
        DeviceConnection connection = getCurrentConnectionConfig();
        String configuredStrategy = connection != null
                ? connection.getString("subscriptionFallbackStrategy", null)
                : null;
        return SubscriptionFallbackStrategy.fromValue(configuredStrategy);
    }

    /**
     * 校验业务条件和参数边界。
     */
    protected DeviceConnection requireConnectionConfig() {
        DeviceConnection connection = getConnectionConfigSnapshot();
        if (connection == null) {
            throw new IllegalStateException("连接配置不存在: " +
                    (deviceInfo != null ? deviceInfo.getDeviceId() : "UNKNOWN"));
        }
        return connection;
    }

    /**
     * 解析或转换业务数据。
     */
    private int resolveIntParameter(Object value, int defaultValue, String name) {
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text) {
            String trimmed = text.trim();
            if (trimmed.isEmpty()) {
                return defaultValue;
            }
            try {
                return Integer.parseInt(trimmed);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Invalid integer parameter " + name + ": " + value, e);
            }
        }
        throw new IllegalArgumentException("Invalid integer parameter " + name + " type: " + value.getClass().getName());
    }
}
