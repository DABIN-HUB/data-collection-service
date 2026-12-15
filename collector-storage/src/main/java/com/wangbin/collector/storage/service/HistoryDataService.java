package com.wangbin.collector.storage.service;

import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.core.config.manager.ConfigManager;
import com.wangbin.collector.core.port.HistoryTelemetrySink;
import com.wangbin.collector.core.processor.ProcessResult;
import com.wangbin.collector.storage.buffer.HistoryBufferOutcome;
import com.wangbin.collector.storage.buffer.HistoryBatchWriter;
import com.wangbin.collector.storage.buffer.HistoryWriteBuffer;
import com.wangbin.collector.storage.buffer.HistoryWriteRequest;
import com.wangbin.collector.storage.config.TdengineProperties;
import com.wangbin.collector.storage.constant.TelemetryStorageJsonKeys;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 历史数据写入与查询服务。
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor_ = @Autowired)
@ConditionalOnProperty(prefix = "telemetry.tdengine", name = "enabled", havingValue = "true")
public class HistoryDataService implements HistoryTelemetrySink {

    private final HistoryWriteBuffer historyWriteBuffer;
    private final HistoryBatchWriter historyBatchWriter;
    private final TimeSeriesService timeSeriesService;
    private final TdengineProperties properties;

    /** 兼容原调用方；历史写入不再查询执行时的设备配置。 */
    public HistoryDataService(HistoryWriteBuffer buffer, HistoryBatchWriter batchWriter, TimeSeriesService service,
                              ConfigManager ignored, TdengineProperties properties) {
        this(buffer, batchWriter, service, properties);
    }

    /**
     * 保存单点历史数据；批量模式启用时先进入短暂聚合，关闭时沿用单条写入路径。
     */
    @Override
    public void savePoint(String deviceId, DataPoint point, ProcessResult processResult) {
        if (!properties.isEnabled() || deviceId == null || point == null || processResult == null) {
            return;
        }
        HistoryWriteRequest request = newRequest(deviceId, point, processResult);
        if (Boolean.TRUE.equals(request.getProcessResult().getMetadata(TelemetryStorageJsonKeys.REQUIRE_STORE_CONFIRMATION))) {
            // 入口回放按条等待 HISTORY；失败交还原队首，不能在短批或第二份重试队列准入时确认。
            timeSeriesService.append(deviceId, request.getProtocolType(), point, request.getProcessResult(), request.getEventTs());
            return;
        }
        if (tryBatch(request)) {
            return;
        }
        historyWriteBuffer.writeOrBuffer(request);
    }

    /**
     * History stage 执行器过载时跳过同步直写，直接进入既有可靠缓冲链路。
     */
    @Override
    public boolean deferPoint(String deviceId,
                              DataPoint point,
                              ProcessResult processResult,
                              RuntimeException cause) {
        if (!properties.isEnabled() || deviceId == null || point == null || processResult == null) {
            return false;
        }
        HistoryBufferOutcome outcome = historyWriteBuffer.deferForRetry(newRequest(deviceId, point, processResult), cause);
        return outcome.buffered();
    }

    /**
     * 查询指定点位的历史数据。
     */
    public List<Map<String, Object>> queryPointHistory(String deviceId,
                                                       String pointId,
                                                       Long startTs,
                                                       Long endTs,
                                                       Integer limit) {
        if (!properties.isEnabled()) {
            return Collections.emptyList();
        }
        return timeSeriesService.query(deviceId, pointId, startTs, endTs, limit);
    }

    @Override
    public boolean isEnabled() {
        return properties.isEnabled();
    }

    private HistoryWriteRequest newRequest(String deviceId, DataPoint point, ProcessResult processResult) {
        Map<String, Object> metadata = processResult.getMetadata() == null ? Map.of() : processResult.getMetadata();
        Object protocol = metadata.get(TelemetryStorageJsonKeys.SOURCE_PROTOCOL);
        Long collected = TimeSeriesService.resolveCollectTime(metadata);
        long eventTs;
        if (collected != null) {
            eventTs = collected;
        } else {
            Object original = metadata.get(TelemetryStorageJsonKeys.SOURCE_EVENT_TS);
            boolean hasEvent = original instanceof Long timestamp && timestamp > 0;
            Object received = metadata.get(TelemetryStorageJsonKeys.RECEIVED_AT);
            eventTs = hasEvent ? (Long) original
                    : received instanceof Long frozen && frozen > 0 ? frozen : System.currentTimeMillis();
            processResult = processResult.snapshot();
            processResult.addMetadata(TelemetryStorageJsonKeys.EVENT_TIME_FALLBACK,
                    hasEvent ? "缺少有效采集时间，使用原事件时间" : "缺少有效采集时间和事件时间，使用历史接收时间");
        }
        return new HistoryWriteRequest(deviceId, protocol instanceof String value && !value.isBlank() ? value : "UNKNOWN",
                point, processResult, eventTs);
    }

    private boolean tryBatch(HistoryWriteRequest request) {
        try {
            return historyBatchWriter.accept(request);
        } catch (RuntimeException exception) {
            HistoryBufferOutcome outcome = historyWriteBuffer.deferForRetry(request, exception);
            if (!outcome.buffered()) {
                log.error("历史批量写入入口异常，且数据未进入可靠补偿链路，设备={}，点位={}，结果={}",
                        request.getDeviceId(), request.getPoint() != null ? request.getPoint().getPointId() : null,
                        outcome);
                throw exception;
            }
            return true;
        }
    }
}
