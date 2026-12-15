package com.wangbin.collector.api.application;

import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics;
import com.wangbin.collector.core.collector.runtime.AcquisitionRuntimeTracker;
import com.wangbin.collector.core.collector.runtime.RuntimeStateCoordinator;
import com.wangbin.collector.core.collector.scheduler.CollectionScheduler;
import com.wangbin.collector.monitor.metrics.ConsoleRuntimeStatusSnapshot;
import com.wangbin.collector.monitor.metrics.SystemResourceMonitorService;
import com.wangbin.collector.monitor.metrics.SystemResourceSnapshot;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/** 采集窗口只在显式查询时聚合，线程池采集不可用不影响主诊断。 */
@Service
@RequiredArgsConstructor
public class AcquisitionDiagnosticsApplicationService {
    private final CollectionScheduler scheduler;
    private final SystemResourceMonitorService resources;
    private final RuntimeStateCoordinator coordinator;
    private final AcquisitionRuntimeTracker tracker;

    public ConsoleRuntimeStatusSnapshot.AcquisitionDetail snapshot() {
        var acquisition = scheduler.getAcquisitionDiagnostics();
        if (!acquisition.enabled()) return new ConsoleRuntimeStatusSnapshot.AcquisitionDetail(acquisition, null);
        Map<String, SystemResourceSnapshot.ThreadPoolSnapshot> executors;
        try {
            executors = Map.copyOf(resources.getThreadPools());
        } catch (RuntimeException unavailable) {
            executors = null;
        }
        Map<String, AcquisitionDiagnostics.QualityReport> quality = new LinkedHashMap<>();
        for (var device : acquisition.devices()) {
            try {
                var report = tracker.observeQuality(device, coordinator.snapshot(device.deviceId()));
                if (report != null) quality.put(device.deviceId(), report);
            } catch (RuntimeException unavailable) {
                // 单台状态读取失败时保留阶段观测，缺失的质量项由调用端显示为未评估。
                quality.remove(device.deviceId());
            }
        }
        return new ConsoleRuntimeStatusSnapshot.AcquisitionDetail(acquisition, executors, Map.copyOf(quality));
    }
}
