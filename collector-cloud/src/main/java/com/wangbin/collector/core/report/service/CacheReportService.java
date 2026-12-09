package com.wangbin.collector.core.report.service;

import com.wangbin.collector.common.domain.alert.AlertNotification;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.core.config.model.ConfigUpdateEvent;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/** 兼容遥测、告警、配置事件及生命周期调用的上报门面。 */
@Service
public class CacheReportService {
    private final CloudReportIngress ingress;
    private final CloudFlushCoordinator flush;

    CacheReportService(CloudReportIngress ingress, CloudFlushCoordinator flush) {
        this.ingress = ingress;
        this.flush = flush;
    }

    @PostConstruct
    public void start() {
        flush.start();
    }

    @PreDestroy
    public void shutdown() {
        flush.shutdown();
    }

    public void reportPoint(String localDeviceId, String method, DataPoint point, Object cacheValue) {
        ingress.reportPoint(localDeviceId, point, cacheValue, flush::triggerImmediateFlush);
    }

    public void reportAlert(AlertNotification notification) {
        ingress.reportAlert(notification);
    }

    @EventListener
    public void handleConfigUpdate(ConfigUpdateEvent event) {
        ingress.handleConfigUpdate(event);
    }
}
