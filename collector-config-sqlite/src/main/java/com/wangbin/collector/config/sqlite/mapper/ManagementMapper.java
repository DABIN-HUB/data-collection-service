package com.wangbin.collector.config.sqlite.mapper;

import com.wangbin.collector.core.config.persistence.DeviceVersionHistory.Version;
import com.wangbin.collector.core.config.persistence.OperationJournal.Event;
import com.wangbin.collector.core.config.persistence.OperationJournal.Query;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** 配置审计与设备版本沿用配置库的会话和事务，不持有独立连接。 */
public interface ManagementMapper {
    @Insert("""
            INSERT INTO dc_operation_audit(request_id, actor, source, device_id, action, result, occurred_ms, revision)
            VALUES(#{requestId},#{actor},#{source},#{deviceId},#{action},#{result},#{occurredMs},#{revision})
            """)
    int appendAudit(Event event);

    @Delete("DELETE FROM dc_operation_audit WHERE sequence <= (SELECT MAX(sequence) FROM dc_operation_audit) - #{cap}")
    int trimAudit(@Param("cap") int cap);

    @Select("SELECT COALESCE(MIN(sequence), 0) FROM dc_operation_audit")
    long firstAuditSequence();

    @Select("""
            <script>
            SELECT sequence,request_id AS requestId,actor,source,device_id AS deviceId,action,result,
                   occurred_ms AS occurredMs,revision FROM dc_operation_audit
            <where>
              <if test="q.actor != null">AND actor = #{q.actor}</if>
              <if test="q.deviceId != null">AND device_id = #{q.deviceId}</if>
              <if test="q.source != null">AND source = #{q.source}</if>
              <if test="q.action != null">AND action = #{q.action}</if>
              <if test="q.result != null">AND result = #{q.result}</if>
              <if test="q.fromMs != null">AND occurred_ms &gt;= #{q.fromMs}</if>
              <if test="q.toMs != null">AND occurred_ms &lt;= #{q.toMs}</if>
              <if test="q.before != null">AND sequence &lt; #{q.before}</if>
            </where>
            ORDER BY sequence DESC LIMIT #{limit}
            </script>
            """)
    List<Event> auditPage(@Param("q") Query query, @Param("limit") int limit);

    @Insert("""
            INSERT INTO dc_device_version(revision,device_id,incarnation,actor,source,operation,snapshot_json,created_ms)
            VALUES(#{v.revision},#{v.deviceId},#{v.incarnation},#{v.actor},#{v.source},#{v.operation},#{json},#{v.createdMs})
            """)
    int appendVersion(@Param("v") Version version, @Param("json") String json);

    @Select("""
            SELECT incarnation FROM dc_device_version WHERE device_id=#{id} AND revision=#{revision}
            """)
    String incarnation(@Param("id") String id, @Param("revision") long revision);

    @Select("""
            SELECT revision,device_id AS deviceId,incarnation,actor,source,operation,created_ms AS createdMs
              FROM dc_device_version WHERE device_id=#{id} AND incarnation=(
                SELECT incarnation FROM dc_device_version WHERE device_id=#{id} ORDER BY revision DESC LIMIT 1)
               AND revision<#{before} ORDER BY revision DESC LIMIT #{limit}
            """)
    List<Version> deviceVersions(@Param("id") String id, @Param("before") long before, @Param("limit") int limit);

    @Select("""
            SELECT snapshot_json FROM dc_device_version WHERE device_id=#{id} AND revision=#{revision}
               AND incarnation=#{incarnation}
            """)
    String versionSnapshot(@Param("id") String id, @Param("revision") long revision, @Param("incarnation") String incarnation);

    @Delete("""
            DELETE FROM dc_device_version WHERE device_id=#{id} AND revision < (
                SELECT revision FROM dc_device_version WHERE device_id=#{id} ORDER BY revision DESC LIMIT 1 OFFSET 49)
            """)
    int trimVersions(@Param("id") String id);
}
