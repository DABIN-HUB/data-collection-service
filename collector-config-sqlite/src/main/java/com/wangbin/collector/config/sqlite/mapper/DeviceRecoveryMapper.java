package com.wangbin.collector.config.sqlite.mapper;

import com.wangbin.collector.core.config.persistence.DeviceRecovery;
import com.wangbin.collector.core.config.persistence.OperationJournal.Identity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/** 只投影设备根记录和意图，不读取版本原文、连接或点位。 */
public interface DeviceRecoveryMapper {
    /** 旧记录没有历史实例时，修订变化即失去连续性；绝不按设备名或相同 ID 继承。 */
    String PROJECTION = """
            SELECT d.device_id AS deviceId, json_extract(d.device_json,'$.deviceName') AS deviceName,
                   CASE WHEN (json_type(d.device_json,'$.deviceId') IS NULL OR json_extract(d.device_json,'$.deviceId')=d.device_id)
                        AND (json_type(d.device_json,'$.id') IS NULL OR json_extract(d.device_json,'$.id')=d.device_id)
                        AND COALESCE(json_extract(d.device_json,'$.deviceId'),json_extract(d.device_json,'$.id'))=d.device_id AND
                        ((json_extract(d.device_json,'$.configSource')='local'
                          AND json_type(d.device_json,'$.temporaryConfig')='true') OR
                         (json_extract(d.device_json,'$.configSource')='remote'
                          AND json_type(d.device_json,'$.temporaryConfig')='false'))
                        THEN json_extract(d.device_json,'$.configSource') END AS source,
                   json_extract(d.device_json,'$.sourceScope') AS scope,
                   COALESCE(v.incarnation, 'revision:' || d.revision) AS incarnation,
                   d.revision, COALESCE(i.intent_sequence,0) AS sequence, i.intent,
                   i.incarnation AS previousInstance, COALESCE(i.revision,0) AS previousRevision,
                   i.outcome, COALESCE(i.recorded_ms,0) AS recordedMs, i.source AS origin,
                   CASE WHEN i.intent='START' THEN (
                       SELECT a.request_id FROM dc_operation_audit a
                       WHERE a.device_id=i.device_id AND a.actor='SYSTEM' AND a.source='INTERNAL'
                         AND a.action=
            """ + "'" + DeviceRecovery.START_PROOF + "'" + """
                             || i.revision || ':' || i.intent_sequence AND a.result='ACCEPTED'
                       ORDER BY a.sequence DESC LIMIT 1
                   ) END AS confirmedSession
              FROM dc_device d
              LEFT JOIN dc_device_version v ON v.device_id=d.device_id AND v.revision=d.revision
              LEFT JOIN dc_runtime_intent i ON i.device_id=d.device_id
            """;

    @Select(PROJECTION + " WHERE d.device_id > #{after} ORDER BY d.device_id LIMIT #{limit}")
    List<DeviceRecovery> page(@Param("after") String after, @Param("limit") int limit);

    @Select(PROJECTION + " WHERE d.device_id = #{id}")
    DeviceRecovery current(@Param("id") String id);

    @Insert("""
            INSERT INTO dc_runtime_intent(device_id, incarnation, revision, intent, intent_sequence,
                                          actor, source, recorded_ms, outcome)
            VALUES(#{d.deviceId},#{d.incarnation},#{d.revision},#{intent},#{sequence},
                   #{user.actor},#{user.source},#{now},'PENDING')
            ON CONFLICT(device_id) DO UPDATE SET incarnation=excluded.incarnation, revision=excluded.revision,
                   intent=excluded.intent, intent_sequence=excluded.intent_sequence, actor=excluded.actor,
                   source=excluded.source, recorded_ms=excluded.recorded_ms, outcome='PENDING'
             WHERE dc_runtime_intent.intent_sequence=#{d.sequence}
            """)
    int begin(@Param("d") DeviceRecovery device, @Param("intent") DeviceRecovery.Intent intent,
              @Param("sequence") long sequence, @Param("user") Identity user, @Param("now") long now);

    @Update("""
            UPDATE dc_runtime_intent SET outcome=#{outcome}
             WHERE device_id=#{d.deviceId} AND incarnation=#{d.incarnation} AND revision=#{d.revision}
               AND intent_sequence=#{sequence} AND outcome='PENDING'
               AND EXISTS (SELECT 1 FROM dc_device WHERE device_id=#{d.deviceId} AND revision=#{d.revision})
            """)
    int finish(@Param("d") DeviceRecovery device, @Param("sequence") long sequence,
               @Param("outcome") DeviceRecovery.Outcome outcome);
}
