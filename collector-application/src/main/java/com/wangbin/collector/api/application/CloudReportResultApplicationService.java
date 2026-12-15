package com.wangbin.collector.api.application;

import com.wangbin.collector.core.report.outbox.CloudReportEvidence;

import com.wangbin.collector.core.report.outbox.CloudReportResultPage;
import com.wangbin.collector.core.report.outbox.CloudReportResultQuery;
import com.wangbin.collector.storage.config.TdengineProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * 云上报结果历史查询入口，不把 Outbox 待办消息当作已完成历史。
 */
@Service
@Slf4j
public class CloudReportResultApplicationService {

    private static final long DEFAULT_WINDOW_MILLIS = 24L * 60 * 60 * 1000;
    private static final long MAX_WINDOW_MILLIS = 31L * 24 * 60 * 60 * 1000;
    private static final int MAX_PAGE_SIZE = 50;
    private static final int MAX_PAGE = 10000;

    private CloudReportEvidence evidence;

    /** 可选旁路观察，未装配时保留原投递与查询能力。 */
    @Autowired(required = false)
    void observeWith(CloudReportEvidence evidence) {
        this.evidence = evidence;
    }

    private final ObjectProvider<CloudReportResultQuery> queryProvider;
    private final TdengineProperties tdengineProperties;

    /** 按消息身份核对整段区间，不复用列表分页和包含结束毫秒的旧查询条件。 */
    public CloudReconciliation.Report reconcile(String deviceId, String gatewayDeviceId, String cloudDeviceId,
                                                 long startTs, long endTs) {
        if (startTs <= 0 || endTs <= startTs || endTs > System.currentTimeMillis() || endTs - startTs > MAX_WINDOW_MILLIS) {
            throw new IllegalArgumentException("请选择不超过三十一天且已结束的有效对账区间");
        }
        var scope = new CloudReconciliation.Scope(filter(deviceId, 128), filter(gatewayDeviceId, 256),
                filter(cloudDeviceId, 256), startTs, endTs);
        var snapshot = evidence == null
                ? new CloudReportEvidence.Snapshot(CloudReportEvidence.State.UNAVAILABLE, java.util.List.of())
                : evidence.snapshot();
        CloudReportResultPage history = CloudReportResultPage.unavailable();
        try {
            CloudReportResultQuery query = queryProvider.getIfAvailable();
            if (query != null) {
                history = query.reconciliation(scope.deviceId(), scope.gatewayDeviceId(), scope.cloudDeviceId(), startTs, endTs);
            } else if (tdengineProperties != null && !tdengineProperties.isEnabled()) {
                history = CloudReportResultPage.disabled();
            }
        } catch (RuntimeException failure) {
            log.warn("对账终态来源不可用，保留独立证据，异常类型={}", failure.getClass().getSimpleName());
        }
        return new CloudReconciliation(scope).evaluate(snapshot, history == null ? CloudReportResultPage.unavailable() : history);
    }

    private String filter(String value, int max) {
        if (value == null) return null;
        if (value.length() > max || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("对账设备或目标标识无效");
        }
        return value.isBlank() ? null : value.trim();
    }

    /** 兼容原构造入口；没有配置证据时，端口缺失只能判定为不可用。 */
    public CloudReportResultApplicationService(ObjectProvider<CloudReportResultQuery> queryProvider) {
        this(queryProvider, null);
    }

    @Autowired
    public CloudReportResultApplicationService(ObjectProvider<CloudReportResultQuery> queryProvider,
                                               @Nullable TdengineProperties tdengineProperties) {
        this.queryProvider = queryProvider;
        this.tdengineProperties = tdengineProperties;
    }

    /**
     * 解析默认时间窗口和分页边界，结果存储不可用时保持计数未知。
     */
    public CloudReportResultPage query(String deviceId, Long startTs, Long endTs, Integer page, Integer limit) {
        long now = System.currentTimeMillis();
        long end = endTs == null ? now : endTs;
        long start = startTs == null ? Math.max(1L, end - DEFAULT_WINDOW_MILLIS) : startTs;
        int pageNumber = page == null ? 1 : page;
        int pageSize = limit == null ? MAX_PAGE_SIZE : limit;
        if (start <= 0 || end < start || end - start > MAX_WINDOW_MILLIS || end > now + 60_000L
                || pageNumber <= 0 || pageNumber > MAX_PAGE || pageSize <= 0 || pageSize > MAX_PAGE_SIZE
                || (long) pageNumber * pageSize > Integer.MAX_VALUE
                || (deviceId != null && deviceId.length() > 128)) {
            throw new IllegalArgumentException("云上报结果查询的设备、时间范围或分页参数无效");
        }
        try {
            CloudReportResultQuery query = queryProvider.getIfAvailable();
            if (query == null) {
                return tdengineProperties != null && !tdengineProperties.isEnabled()
                        ? CloudReportResultPage.disabled() : CloudReportResultPage.unavailable();
            }
            CloudReportResultPage result = query.query(deviceId == null || deviceId.isBlank() ? null : deviceId.trim(),
                    start, end, pageNumber, pageSize);
            return result != null ? result : CloudReportResultPage.unavailable();
        } catch (RuntimeException exception) {
            log.warn("云上报结果历史查询不可用，异常类型={}", exception.getClass().getSimpleName());
            return CloudReportResultPage.unavailable();
        }
    }
}
