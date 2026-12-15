package com.wangbin.collector.api.application;

import com.wangbin.collector.core.cache.aspect.TelemetryPostProcessPipeline;
import com.wangbin.collector.core.cache.aspect.TelemetryPressure;
import com.wangbin.collector.core.cache.ingress.TelemetryIngressBuffer;
import com.wangbin.collector.core.collector.scheduler.CollectionScheduler;
import com.wangbin.collector.core.connection.manager.ConnectionManager;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.Executor;

/** 聚合调度与下游的内存观测；不依赖正在故障的 Redis、存储或云平台响应。 */
@Service
public class CollectionPressureApplicationService {
    private final CollectionScheduler scheduler;
    private final ConnectionManager connections;
    private final TelemetryPostProcessPipeline pipeline;
    private final Executor entry;
    private final TelemetryIngressBuffer ingress;

    public CollectionPressureApplicationService(CollectionScheduler scheduler, ConnectionManager connections,
                                                TelemetryPostProcessPipeline pipeline,
                                                @Qualifier("cacheAsyncExecutor") Executor entry,
                                                TelemetryIngressBuffer ingress) {
        this.ingress = ingress;
        this.scheduler = scheduler;
        this.connections = connections;
        this.pipeline = pipeline;
        this.entry = entry;
    }

    public record Device(CollectionScheduler.DevicePressure dispatch, ConnectionManager.HeartbeatPressure heartbeat) { }
    public record Snapshot(long generatedAt, List<Device> devices, List<TelemetryPressure.Snapshot> stages,
                           TelemetryIngressBuffer.LocalPressure ingress) { }

    public Snapshot snapshot() {
        List<Device> devices = scheduler.getDevicePressure().stream().map(row -> new Device(row,
                connections.heartbeatPressure(row.deviceId(), row.generation()))).toList();
        return new Snapshot(System.currentTimeMillis(), devices, pipeline.pressureSnapshot(entry), ingress.localPressure());
    }
}
