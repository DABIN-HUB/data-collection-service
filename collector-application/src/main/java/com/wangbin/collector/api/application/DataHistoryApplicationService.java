package com.wangbin.collector.api.application;

import com.wangbin.collector.api.controller.dto.AlarmHistoryDataResponse;
import com.wangbin.collector.api.controller.dto.HistoryDataResponse;
import com.wangbin.collector.storage.service.AlarmHistoryService;
import com.wangbin.collector.storage.service.HistoryDataService;
import com.wangbin.collector.storage.service.TimeSeriesService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 控制台历史数据查询应用服务。
 *
 * <p>只负责 TDengine 点位历史和告警历史查询，并保留存储未启用时的 disabled 响应语义。</p>
 */
@Slf4j
@Service
public class DataHistoryApplicationService {

    private static final String STATUS_SUCCESS = "success";
    private static final String STATUS_ERROR = "error";
    private static final String STATUS_DISABLED = "disabled";

    private final HistoryDataService historyDataService;
    private final AlarmHistoryService alarmHistoryService;
    private final TimeSeriesService timeSeriesService;

    /** 保留既有列表契约的包内构造入口，不参与生产装配。 */
    DataHistoryApplicationService(ObjectProvider<HistoryDataService> historyDataServiceProvider,
                                  ObjectProvider<AlarmHistoryService> alarmHistoryServiceProvider) {
        this(historyDataServiceProvider, alarmHistoryServiceProvider, null);
    }

    /**
     * 创建控制台历史数据查询应用服务。
     *
     * @param historyDataServiceProvider 历史数据服务提供器
     * @param alarmHistoryServiceProvider 告警历史服务提供器
     * @param timeSeriesProvider 可选的时序只读分页入口
     */
    @Autowired
    public DataHistoryApplicationService(ObjectProvider<HistoryDataService> historyDataServiceProvider,
                                         ObjectProvider<AlarmHistoryService> alarmHistoryServiceProvider,
                                         ObjectProvider<TimeSeriesService> timeSeriesProvider) {
        this.historyDataService = historyDataServiceProvider.getIfAvailable();
        this.alarmHistoryService = alarmHistoryServiceProvider.getIfAvailable();
        this.timeSeriesService = timeSeriesProvider == null ? null : timeSeriesProvider.getIfAvailable();
    }

    /** 分页响应保留列表字段，附加本次查询的事件时间边界和继续读取证据。 */
    public record PointHistoryPage(String status, String message, String deviceId, String pointId,
                                   long startTs, long endTs, Long beforeTs, Integer count,
                                   List<Map<String, Object>> data, Integer effectiveLimit, Long firstTs,
                                   Long lastTs, String coverage, Boolean hasMore, Long nextBeforeTs, long timestamp,
                                   String beforePosition, String nextBeforePosition, String pagination) {
    }

    /** 按本地设备和稳定点位查询。错误与未启用均不返回空列表或伪造计数。 */
    public PointHistoryPage getPointHistoryPage(String deviceId, String pointId, long startTs, long endTs,
                                                Integer limit, Long beforeTs) {
        return getPointHistoryPage(deviceId, pointId, startTs, endTs, limit, beforeTs, null);
    }

    /** 同毫秒未读完时连同行位置原样续读，不能仅减去一毫秒。 */
    public PointHistoryPage getPointHistoryPage(String deviceId, String pointId, long startTs, long endTs,
                                                Integer limit, Long beforeTs, String beforePosition) {
        String status = STATUS_DISABLED;
        String message = "TDengine 历史存储未启用";
        try {
            if (historyDataService != null && historyDataService.isEnabled()) {
                if (timeSeriesService == null) {
                    throw new IllegalStateException("历史分页服务不可用");
                }
                TimeSeriesService.HistoryPage page = timeSeriesService.queryHistoryPage(
                        deviceId, pointId, startTs, endTs, limit, beforeTs, beforePosition);
                return new PointHistoryPage(STATUS_SUCCESS, null, deviceId, pointId, startTs, endTs, beforeTs,
                        page.data().size(), page.data(), page.effectiveLimit(), page.firstTs(), page.lastTs(),
                        page.coverage().name(), page.hasMore(), page.nextBeforeTs(), System.currentTimeMillis(),
                        beforePosition, page.nextBeforePosition(), TimeSeriesService.HISTORY_PAGINATION);
            }
        } catch (RuntimeException exception) {
            log.warn("读取历史分页失败，设备={}，点位={}，类型={}", deviceId, pointId, exception.getClass().getSimpleName());
            status = STATUS_ERROR;
            message = exception instanceof IllegalArgumentException
                    ? "请核对点位、续读边界和时间范围（最多 31 天）" : "历史记录查询失败";
        }
        return new PointHistoryPage(status, message, deviceId, pointId, startTs, endTs, beforeTs,
                null, null, null, null, null, null, null, null, System.currentTimeMillis(), null, null, null);
    }

    /**
     * 查询点位历史数据。
     *
     * @param deviceId 本地设备唯一标识
     * @param pointId 稳定点位唯一标识
     * @param startTs 查询开始时间戳
     * @param endTs 查询结束时间戳
     * @param limit 返回数量上限
     * @return 点位历史数据响应
     */
    public HistoryDataResponse getPointHistory(String deviceId,
                                               String pointId,
                                               Long startTs,
                                               Long endTs,
                                               Integer limit) {
        try {
            if (historyDataService == null || !historyDataService.isEnabled()) {
                return HistoryDataResponse.builder()
                        .status(STATUS_DISABLED)
                        .message("TDengine 历史存储未启用")
                        .deviceId(deviceId)
                        .pointId(pointId)
                        .build();
            }
            List<Map<String, Object>> rows = historyDataService.queryPointHistory(
                    deviceId, pointId, startTs, endTs, limit);
            return HistoryDataResponse.builder()
                    .status(STATUS_SUCCESS)
                    .deviceId(deviceId)
                    .pointId(pointId)
                    .count(rows.size())
                    .data(rows)
                    .startTs(startTs)
                    .endTs(endTs)
                    .timestamp(System.currentTimeMillis())
                    .build();
        } catch (Exception exception) {
            log.error("查询历史数据失败，设备={}，点位={}", deviceId, pointId, exception);
            return HistoryDataResponse.builder()
                    .status(STATUS_ERROR)
                    .message("查询失败: " + exception.getMessage())
                    .deviceId(deviceId)
                    .pointId(pointId)
                    .build();
        }
    }

    /**
     * 查询最近告警历史。
     *
     * @return 告警历史响应
     */
    public AlarmHistoryDataResponse getRecentAlarmHistory(String deviceId,
                                                          String pointId,
                                                          String pointCode,
                                                          String level,
                                                          String ruleId,
                                                          Long startTs,
                                                          Long endTs,
                                                          Integer limit) {
        try {
            if (alarmHistoryService == null || !alarmHistoryService.isEnabled()) {
                return alarmDisabledResponse(deviceId, pointId, pointCode, level, ruleId, startTs, endTs);
            }
            List<Map<String, Object>> rows = alarmHistoryService.queryRecentAlarmHistory(
                    deviceId, pointId, pointCode, level, ruleId, startTs, endTs, limit);
            long total = alarmHistoryService.countRecentAlarmHistory(
                    deviceId, pointId, pointCode, level, ruleId, startTs, endTs);
            return alarmSuccessResponse(deviceId, pointId, pointCode, level, ruleId, startTs, endTs, rows, total);
        } catch (Exception exception) {
            log.error("查询最近告警历史失败，设备={}，点位={}，点位编码={}，级别={}，规则={}",
                    deviceId, pointId, pointCode, level, ruleId, exception);
            return AlarmHistoryDataResponse.builder()
                    .status(STATUS_ERROR)
                    .message("查询失败: " + exception.getMessage())
                    .count(0)
                    .data(Collections.emptyList())
                    .build();
        }
    }

    /**
     * 查询指定设备的告警历史。
     *
     * @return 告警历史响应
     */
    public AlarmHistoryDataResponse getAlarmHistory(String deviceId,
                                                    String pointId,
                                                    String pointCode,
                                                    String level,
                                                    String ruleId,
                                                    Long startTs,
                                                    Long endTs,
                                                    Integer limit) {
        try {
            if (alarmHistoryService == null || !alarmHistoryService.isEnabled()) {
                return AlarmHistoryDataResponse.builder()
                        .status(STATUS_DISABLED)
                        .message("TDengine 告警历史存储未启用")
                        .deviceId(deviceId)
                        .build();
            }
            List<Map<String, Object>> rows = alarmHistoryService.queryAlarmHistory(
                    deviceId, pointId, pointCode, level, ruleId, startTs, endTs, limit);
            return AlarmHistoryDataResponse.builder()
                    .status(STATUS_SUCCESS)
                    .deviceId(deviceId)
                    .pointId(pointId)
                    .pointCode(pointCode)
                    .level(level)
                    .ruleId(ruleId)
                    .count(rows.size())
                    .data(rows)
                    .startTs(startTs)
                    .endTs(endTs)
                    .timestamp(System.currentTimeMillis())
                    .build();
        } catch (Exception exception) {
            log.error("查询告警历史失败，设备={}，点位={}，点位编码={}，级别={}，规则={}",
                    deviceId, pointId, pointCode, level, ruleId, exception);
            return AlarmHistoryDataResponse.builder()
                    .status(STATUS_ERROR)
                    .message("查询失败: " + exception.getMessage())
                    .deviceId(deviceId)
                    .build();
        }
    }

    /**
     * 构建告警历史未启用响应。
     */
    private AlarmHistoryDataResponse alarmDisabledResponse(String deviceId,
                                                           String pointId,
                                                           String pointCode,
                                                           String level,
                                                           String ruleId,
                                                           Long startTs,
                                                           Long endTs) {
        return AlarmHistoryDataResponse.builder()
                .status(STATUS_DISABLED)
                .message("TDengine 告警历史存储未启用")
                .deviceId(deviceId)
                .pointId(pointId)
                .pointCode(pointCode)
                .level(level)
                .ruleId(ruleId)
                .count(0)
                .data(Collections.emptyList())
                .startTs(startTs)
                .endTs(endTs)
                .build();
    }

    /**
     * 构建告警历史成功响应。
     */
    private AlarmHistoryDataResponse alarmSuccessResponse(String deviceId,
                                                          String pointId,
                                                          String pointCode,
                                                          String level,
                                                          String ruleId,
                                                          Long startTs,
                                                          Long endTs,
                                                          List<Map<String, Object>> rows,
                                                          long total) {
        return AlarmHistoryDataResponse.builder()
                .status(STATUS_SUCCESS)
                .deviceId(deviceId)
                .pointId(pointId)
                .pointCode(pointCode)
                .level(level)
                .ruleId(ruleId)
                .count(rows.size())
                .total(total)
                .data(rows)
                .startTs(startTs)
                .endTs(endTs)
                .timestamp(System.currentTimeMillis())
                .build();
    }
}
