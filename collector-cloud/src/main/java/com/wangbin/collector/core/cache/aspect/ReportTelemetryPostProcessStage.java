package com.wangbin.collector.core.cache.aspect;

import com.wangbin.collector.common.constant.MessageConstant;
import com.wangbin.collector.core.collector.runtime.AcquisitionRuntimeTracker;
import com.wangbin.collector.core.processor.ProcessResultMetadataKeys;
import com.wangbin.collector.core.report.model.ReportData.AcquisitionSource;
import com.wangbin.collector.core.report.outbox.CloudReportEvidence;
import com.wangbin.collector.core.report.service.CacheReportService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 定义当前模块的业务组件。
 */
@Component
@Order(40)
@RequiredArgsConstructor
class ReportTelemetryPostProcessStage implements TelemetryPostProcessStage {

    private final CacheReportService cacheReportService;
    private boolean observeDelivery;
    private CloudReportEvidence evidence;

    /** 对账独立于耗时观测，不要求装配运行监控。 */
    @Autowired(required = false)
    void recordWith(CloudReportEvidence evidence) {
        this.evidence = evidence;
    }

    @Override
    public void onUnconfirmed(TelemetryPostProcessContext context, boolean rejected) {
        if (evidence != null) {
            evidence.beforeMessage(rejected ? CloudReportEvidence.Kind.REPORT_REJECTED
                    : CloudReportEvidence.Kind.PREPARATION_UNKNOWN, context.deviceId(), null);
        }
    }

    @Autowired(required = false)
    void observeWith(AcquisitionRuntimeTracker tracker) {
        observeDelivery = tracker.monitoringEnabled();
    }

    /**
     * 执行当前业务逻辑。
     */
    @Override
    public TelemetryStageType type() {
        return TelemetryStageType.REPORT;
    }

    /**
     * 执行当前业务逻辑。
     */
    @Override
    public String name() {
        return "report";
    }

    /**
     * 执行当前业务逻辑。
     */
    @Override
    public boolean enabled(TelemetryPostProcessContext context) {
        return context.processResult() != null
                && context.point() != null
                && (context.point().isReportEnabled() || context.point().isEventReportingEnabled());
    }

    /**
     * 处理当前业务流程。
     */
    @Override
    public void process(TelemetryPostProcessContext context) {
        AcquisitionSource source = acquisitionSource(context);
        if (source != null) {
            cacheReportService.reportSample(source, context.point(), context.processResult());
            return;
        }
        cacheReportService.reportPoint(
                context.deviceId(),
                MessageConstant.MESSAGE_TYPE_PROPERTY_POST,
                context.point(),
                context.processResult()
        );
    }

    /** 只处理明确未入执行器的本代任务，绝不重跑已开始但结果不明的业务决策。 */
    @Override
    public boolean onRejected(TelemetryPostProcessContext context, java.util.concurrent.RejectedExecutionException cause) {
        return context.live() && resume(context);
    }

    @Override
    public boolean recover(TelemetryPostProcessContext context) {
        return resume(context);
    }

    private boolean resume(TelemetryPostProcessContext context) {
        String id = context.deviceId();
        Long generation = context.generation();
        var guard = context.guard();
        Object token = context.processResult().getMetadata(ProcessResultMetadataKeys.CONFIG_VERSION);
        if (guard == null || generation == null || generation <= 0 || id == null || !id.equals(context.point().getDeviceId())
                || !(token instanceof Long || token instanceof Integer) || context.sampleAt() <= 0L
                || context.sampleAt() > System.currentTimeMillis() || context.source() == null || context.source().isBlank()
                || "CACHE_READ".equals(context.source()) || "UNKNOWN".equals(context.source())) return false;
        // 入口重放没有可重用的事件消息 ID；重跑事件决策可能产生另一条业务事件，保留原件待核对。
        if (context.historicalOnly() && (context.historySource() == null || context.point().isEventReportingEnabled())) {
            return false;
        }
        long version = ((Number) token).longValue();
        // 只有同进程同代才保留原采集门。重放不能借用接收进程的版本号，也不授予新代次耗时。
        return cacheReportService.resumeSample(id, context.point(), context.processResult(), acquisitionSource(context),
                version, context.sampleAt(), () -> guard.isCurrent(id, generation) && (context.historicalOnly() || context.live())
                        && (context.historySource() == null || context.historySource().equals(
                        guard.runningSource(id, generation, version))));
    }

    /** 无运行归属的上报不得用当前设备补代次。 */
    private AcquisitionSource acquisitionSource(TelemetryPostProcessContext context) {
        if (!observeDelivery) return null;
        try {
            String id = context.deviceId();
            if (id == null || id.isBlank() || !id.equals(context.point().getDeviceId()) || !context.live()) {
                return null;
            }
            return new AcquisitionSource(id, context.guard().runtimeId(), context.generation());
        } catch (RuntimeException unavailable) {
            return null;
        }
    }
}
