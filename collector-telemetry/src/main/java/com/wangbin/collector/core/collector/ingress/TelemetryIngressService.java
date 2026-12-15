package com.wangbin.collector.core.collector.ingress;

import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.core.cache.aspect.CollectorDataPostProcessor;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.TimeSource;
import com.wangbin.collector.core.processor.ProcessResult;
import com.wangbin.collector.core.processor.ProcessContext;
import com.wangbin.collector.core.processor.DataQualityProcessor;
import com.wangbin.collector.core.processor.ProcessResultMetadataKeys;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Unified ingress for 遥测 produced by 协议 callbacks.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TelemetryIngressService {

    private final CollectorDataPostProcessor dataPostProcessor;
    private final DataQualityProcessor dataQualityProcessor;

    /**
     * 写入或持久化业务数据。
     */
    public void append(String deviceId, DataPoint point, ProcessResult processResult) {
        if (deviceId == null || deviceId.isBlank() || point == null || processResult == null) {
            return;
        }
        try {
            dataPostProcessor.savePointAsync(deviceId, point, processResult);
        } catch (Exception e) {
            log.error("遥测 ingress 追加 失败, 设备={}, 点位={}",
                    deviceId, point.getPointId(), e);
        }
    }

    public void append(String deviceId, DataPoint point, ProcessResult processResult, Long generation) {
        if (deviceId == null || deviceId.isBlank() || point == null || processResult == null) {
            return;
        }
        try {
            dataPostProcessor.savePointAsync(deviceId, point, processResult, generation);
        } catch (Exception e) {
            log.error("遥测 ingress 追加 失败, 设备={}, 点位={}",
                    deviceId, point.getPointId(), e);
        }
    }

    /**
     * 写入或持久化业务数据。
     */
    public ProcessResult appendRaw(String deviceId,
                                   DataPoint point,
                                   Object rawValue,
                                   Integer sourceQuality,
                                   Long collectTime,
                                   String source) {
        return processRaw(deviceId, point, rawValue, sourceQuality, collectTime, source, null, null,
                System.currentTimeMillis());
    }

    /** 原生回调必须传入实例绑定的代次与配置版本，不能在迟到回调时借用当前运行身份。 */
    public ProcessResult appendRaw(String deviceId, DataPoint point, Object rawValue, Integer sourceQuality,
                                   Long collectTime, String source, Long generation, Long configVersion) {
        return appendRaw(deviceId, point, rawValue, sourceQuality, collectTime, source, generation, configVersion,
                System.currentTimeMillis());
    }

    /** 同一次回调与缓存共用首次接收时间，无上游时标时不在逐点处理阶段重新取时。 */
    public ProcessResult appendRaw(String deviceId, DataPoint point, Object rawValue, Integer sourceQuality,
                                   Long collectTime, String source, Long generation, Long configVersion, long receivedAt) {
        if (generation == null || configVersion == null || receivedAt <= 0) {
            return DataQualityProcessor.rejectedSample(rawValue, "原生采样缺少运行身份或接收时间");
        }
        return processRaw(deviceId, point, rawValue, sourceQuality, collectTime, source, generation, configVersion, receivedAt);
    }

    private ProcessResult processRaw(String deviceId, DataPoint point, Object rawValue, Integer sourceQuality,
                                     Long collectTime, String source, Long generation, Long configVersion, long receivedAt) {
        if (deviceId == null || deviceId.isBlank() || point == null) {
            throw new IllegalArgumentException("设备标识和点位不能为空");
        }
        long resolvedCollectTime = collectTime != null && collectTime > 0
                ? collectTime : receivedAt;
        Object processedValue = applyLinearTransform(point, rawValue);
        int quality = sourceQuality != null ? sourceQuality : 0;
        ProcessContext context;
        if (generation != null) {
            context = DataQualityProcessor.sampleContext(deviceId, generation, configVersion, resolvedCollectTime, quality);
        } else {
            context = ProcessContext.simpleContext(deviceId);
            context.setCollectTime(resolvedCollectTime);
            context.setRawQuality(quality);
        }
        ProcessResult result = dataQualityProcessor.process(context, point, processedValue);
        if (generation != null && result.isSkipped() && result.getQuality() < 0) return result;
        if (sourceQuality != null && sourceQuality >= 0 && sourceQuality <= 100) {
            result.setQuality(Math.min(result.getQuality(), sourceQuality));
        } else {
            result.setQuality(-1);
        }
        result.addMetadata(ProcessResultMetadataKeys.RAW_VALUE, rawValue);
        result.addMetadata(ProcessResultMetadataKeys.PROCESSED_VALUE, processedValue);
        result.addMetadata(ProcessResultMetadataKeys.COLLECT_TIME, resolvedCollectTime);
        result.addMetadata(ProcessResultMetadataKeys.COLLECT_TIME_SOURCE,
                (collectTime != null && collectTime > 0 ? TimeSource.UPSTREAM : TimeSource.INGRESS_FALLBACK).name());
        result.addMetadata(ProcessResultMetadataKeys.SOURCE,
                source == null || source.isBlank() ? "EDGE_GATEWAY" : source);
        if (configVersion != null) result.addMetadata(ProcessResultMetadataKeys.CONFIG_VERSION, configVersion);
        if (generation != null) append(deviceId, point, result, generation);
        else append(deviceId, point, result);
        return result;
    }

    /**
     * 处理当前业务流程。
     */
    private Object applyLinearTransform(DataPoint point, Object rawValue) {
        if (!(rawValue instanceof Number number)) {
            return rawValue;
        }
        double factor = point.getScalingFactor() != null ? point.getScalingFactor() : 1.0d;
        double offset = point.getOffset() != null ? point.getOffset() : 0.0d;
        if (Double.compare(factor, 1.0d) == 0 && Double.compare(offset, 0.0d) == 0) {
            return rawValue;
        }
        return number.doubleValue() * factor + offset;
    }
}
