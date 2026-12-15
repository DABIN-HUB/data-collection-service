package com.wangbin.collector.storage.repository;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** 仅查询目标库的保留元数据。库名作为值绑定，不切库、不触发历史表初始化。 */
@Mapper
public interface DiagnosticCapacityMapper {
    record Policy(String name, String retention) { }

    /** 多取一行用于拒绝非唯一结果，不返回其他库的配置或完整建库语句。 */
    @Select("""
            SELECT name, `keep` AS retention FROM information_schema.ins_databases
            WHERE name = #{database} LIMIT 2
            """)
    @Options(useCache = false)
    List<Policy> readPolicy(@Param("database") String database);
}
