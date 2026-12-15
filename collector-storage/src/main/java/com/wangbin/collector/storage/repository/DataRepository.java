package com.wangbin.collector.storage.repository;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;

/**
 * 定义当前模块的业务契约。
 */
@Mapper
public interface DataRepository {

    /**
     * 创建并返回业务对象。
     */
    void createDatabase(@Param("database") String database, @Param("keepDays") Integer keepDays);

    /**
     * 创建并返回业务对象。
     */
    void createStable(@Param("database") String database, @Param("superTable") String superTable);

    void createStableV2(@Param("database") String database, @Param("superTable") String superTable);

    /**
     * 记录或统计业务状态。
     */
    Long countStable(@Param("database") String database, @Param("stableName") String stableName);

    /**
     * 记录或统计业务状态。
     */
    Long countColumn(@Param("database") String database,
                     @Param("tableName") String tableName,
                     @Param("columnName") String columnName);

    List<Map<String, Object>> showCreateStable(@Param("database") String database,
                                               @Param("tableName") String tableName);

    /**
     * 执行当前业务逻辑。
     */
    void addTelemetryUnitColumn(@Param("database") String database,
                                @Param("superTable") String superTable);

    /**
     * 写入或持久化业务数据。
     */
    void insertTelemetry(@Param("database") String database,
                         @Param("subTable") String subTable,
                         @Param("eventTs") long eventTs,
                         @Param("pointId") String pointId,
                         @Param("pointCode") String pointCode,
                         @Param("pointName") String pointName,
                         @Param("valueText") String valueText,
                         @Param("unit") String unit,
                         @Param("quality") Integer quality,
                         @Param("success") Boolean success,
                         @Param("message") String message,
                         @Param("rawJson") String rawJson,
                         @Param("processedJson") String processedJson,
                         @Param("metadataJson") String metadataJson);

    /** 返回数据库实际影响行数，不用输入行数代替写入回执。 */
    int insertTelemetryV2(@Param("database") String database,
                           @Param("subTable") String subTable,
                           @Param("eventTs") long eventTs,
                           @Param("pointKey") String pointKey,
                           @Param("pointId") String pointId,
                           @Param("pointCode") String pointCode,
                           @Param("pointName") String pointName,
                           @Param("valueText") String valueText,
                           @Param("unit") String unit,
                           @Param("quality") Integer quality,
                           @Param("success") Boolean success,
                           @Param("message") String message,
                           @Param("rawJson") String rawJson,
                           @Param("processedJson") String processedJson,
                           @Param("metadataJson") String metadataJson);

    /**
     * 批量写入同一 V2 子表的历史遥测行，调用方必须先按设备子表分组。
     */
    int insertTelemetryV2Batch(@Param("database") String database,
                                @Param("subTable") String subTable,
                                @Param("rows") List<TelemetryInsertRow> rows);

    /**
     * 批量写入多个 V2 子表，调用方必须保证每个 table 片段仍然对应原设备子表。
     */
    int insertTelemetryV2MultiTableBatch(@Param("database") String database,
                                          @Param("tables") List<TdengineTableRows> tables);

    /** 只允许写入本库、本表族且设备标签严格匹配的子表（包括尚无记录的空表）。 */
    String historyOwner(@Param("database") String database, @Param("stable") String stable,
                        @Param("child") String child);

    /** 只读已核定的本地设备历史，按事件、存储时刻、复合键依次续读。 */
    List<Map<String, Object>> readHistory(@Param("database") String database, @Param("stable") String stable,
                                          @Param("deviceId") String deviceId, @Param("pointId") String pointId,
                                          @Param("startTs") Long startTs, @Param("endTs") Long endTs,
                                          @Param("limit") int limit, @Param("v2") boolean v2,
                                          @Param("beforeTick") Long beforeTick, @Param("afterKey") String afterKey,
                                          @Param("includeLegacy") boolean includeLegacy,
                                          @Param("child") String child, @Param("alternate") String alternate);
}
