package com.wangbin.collector.config.sqlite.mapper;

import com.wangbin.collector.core.config.persistence.ConfigurationRevision;
import com.wangbin.collector.core.config.persistence.ConnectionConfiguration;
import com.wangbin.collector.core.config.persistence.DeviceVersionHistory.Source;
import com.wangbin.collector.core.config.persistence.DeviceVersionHistory.Version;
import com.wangbin.collector.core.config.persistence.GatewaySetting;
import com.wangbin.collector.core.config.persistence.MigrationRecord;
import com.wangbin.collector.core.config.persistence.PointConfiguration;
import com.wangbin.collector.core.config.persistence.ProtocolProfile;
import com.wangbin.collector.core.config.persistence.RemoteSnapshot;
import com.wangbin.collector.core.config.persistence.SqliteConfigService.DiagnosticCounts;
import com.wangbin.collector.core.config.persistence.StoredDeviceSummary;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Select;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

/** SQLite 配置业务的 MyBatis Mapper；连接、事务和 CAS 编排由 ServiceImpl 负责。 */
public interface SqliteConfigMapper extends ProjectCatalogMapper, ManagementMapper {
    /** 同一语句限制本地目标和修订。没有匹配的设备不能当作零个点位。 */
    @Select("""
            SELECT COUNT(p.point_id) AS pointCount,
                   COUNT(CASE WHEN p.status=1 THEN 1 END) AS enabledCount,
                   EXISTS(SELECT 1 FROM dc_device_connection c WHERE c.device_id=d.device_id) AS connectionPresent
              FROM dc_device d LEFT JOIN dc_device_point p ON p.device_id=d.device_id
             WHERE d.device_id=#{id} AND d.revision=#{revision}
               AND json_extract(d.device_json,'$.configSource')='local'
               AND json_type(d.device_json,'$.temporaryConfig')='true'
             GROUP BY d.device_id
            """)
    DiagnosticCounts diagnosticCounts(@Param("id") String id, @Param("revision") long revision);

    /** 只在读侧从同实例相邻原件生成摘要，不保存配置明文差异，也不跨越历史保留边界。 */
    @Override
    @Select("""
            SELECT v.revision,v.device_id AS deviceId,v.incarnation,v.actor,v.source,v.operation,v.created_ms AS createdMs,
                   CASE v.operation
                     WHEN 'CREATE' THEN '创建设备，点位 ' || json_array_length(v.snapshot_json,'$.points')
                     WHEN 'DELETE' THEN '删除设备，删除前点位 ' || json_array_length(v.snapshot_json,'$.points')
                     ELSE CASE WHEN p.revision IS NULL THEN '更新设备，前版未知，点位 '
                               ELSE '更新设备，' ||
                                 CASE WHEN json_remove(p.snapshot_json,'$.points','$.connection','$.device.updateTime')
                                    IS NOT json_remove(v.snapshot_json,'$.points','$.connection','$.device.updateTime')
                                      THEN '设备字段变更，' ELSE '' END ||
                                 CASE WHEN json_extract(p.snapshot_json,'$.connection') IS NOT json_extract(v.snapshot_json,'$.connection')
                                      THEN '连接配置变更，' ELSE '' END ||
                                 CASE WHEN json_extract(p.snapshot_json,'$.points') IS NOT json_extract(v.snapshot_json,'$.points')
                                      THEN '点位配置变更，' ELSE '' END ||
                                 '点位 ' || json_array_length(p.snapshot_json,'$.points') || ' → ' END ||
                            json_array_length(v.snapshot_json,'$.points') END AS changeSummary
              FROM dc_device_version v LEFT JOIN dc_device_version p ON p.revision=(
                   SELECT MAX(prev.revision) FROM dc_device_version prev WHERE prev.device_id=v.device_id
                      AND prev.incarnation=v.incarnation AND prev.revision<v.revision)
             WHERE v.device_id=#{id} AND v.incarnation=(
                   SELECT incarnation FROM dc_device_version WHERE device_id=#{id} ORDER BY revision DESC LIMIT 1)
               AND v.revision<#{before} ORDER BY v.revision DESC LIMIT #{limit}
            """)
    List<Version> deviceVersions(@Param("id") String id, @Param("before") long before, @Param("limit") int limit);

    /** 条件与插入共用同一个写事务。无版本原件、已被替换或时间倒退均不认领。 */
    @Select("""
            SELECT COUNT(*) FROM dc_device d JOIN dc_device_version v
              ON v.device_id=d.device_id AND v.revision=d.revision
             WHERE d.device_id=#{s.deviceId} AND d.revision=#{s.revision} AND v.incarnation=#{s.incarnation}
               AND v.operation IN ('CREATE','UPDATE') AND v.created_ms>0 AND v.created_ms<=#{started}
               AND json_extract(d.device_json,'$.configSource')='local'
               AND json_type(d.device_json,'$.temporaryConfig')='true'
               AND (json_extract(d.device_json,'$.sourceScope') IS NULL
                    OR json_extract(d.device_json,'$.sourceScope')='local:default')
               AND json_extract(d.device_json,'$.protocolType')=#{s.protocol}
               AND NOT EXISTS (SELECT 1 FROM dc_point_semantic_interval i WHERE i.device_id=d.device_id
                  AND i.incarnation=v.incarnation AND (i.revision>=v.revision OR i.started_ms>=#{started}))
            """)
    int canActivate(@Param("s") Source source, @Param("started") long started);

    /** 仅对上次实际存在、本次不再存在的点记录移除，不能取上次保存的版本代替。 */
    @Insert("""
            INSERT INTO dc_point_semantic_interval(device_id,incarnation,point_id,revision,started_ms,semantic_hash,unit)
            SELECT i.device_id,i.incarnation,i.point_id,#{s.revision},#{started},#{absent},NULL
              FROM dc_point_semantic_interval i WHERE i.device_id=#{s.deviceId} AND i.incarnation=#{s.incarnation}
               AND i.revision=(SELECT MAX(r.revision) FROM dc_point_semantic_interval r
                               WHERE r.device_id=#{s.deviceId} AND r.incarnation=#{s.incarnation})
               AND i.semantic_hash<>#{absent} AND NOT EXISTS (SELECT 1 FROM dc_device_point p
                     WHERE p.device_id=i.device_id AND p.point_id=i.point_id)
            """)
    int recordRemovedPoints(@Param("s") Source source, @Param("started") long started, @Param("absent") String absent);

    @Insert("""
            INSERT INTO dc_point_semantic_interval(device_id,incarnation,point_id,revision,started_ms,semantic_hash,unit)
            SELECT #{s.deviceId},#{s.incarnation},p.point_id,#{s.revision},#{started},
                   json_extract(j.value,'$.hash'),json_extract(j.value,'$.unit')
              FROM json_each(#{points}) j CROSS JOIN dc_device_point p
             WHERE p.device_id=#{s.deviceId} AND p.point_id=json_extract(j.value,'$.pointId')
            """)
    int recordActivePoints(@Param("s") Source source, @Param("started") long started, @Param("points") String points);

    /** 只投影同实例保留窗口内的一个点位；删除后不能把同名新设备拼到旧时间线。 */
    @Select("""
            SELECT v.revision,v.incarnation,v.created_ms AS savedAt,v.operation,
                   json_extract(v.snapshot_json,'$.device.protocolType') AS protocol,
                   (SELECT p.value FROM json_each(v.snapshot_json,'$.points') p
                    WHERE json_extract(p.value,'$.pointId')=#{pointId} LIMIT 1) AS pointJson,
                   i.started_ms AS effectiveAt,i.semantic_hash AS semanticHash,i.unit AS recordedUnit
              FROM dc_device_version v LEFT JOIN dc_point_semantic_interval i
                ON i.device_id=v.device_id AND i.incarnation=v.incarnation AND i.revision=v.revision AND i.point_id=#{pointId}
             WHERE v.device_id=#{id} AND v.incarnation=#{incarnation}
             ORDER BY v.revision ASC LIMIT 51
            """)
    List<com.wangbin.collector.core.config.persistence.DeviceVersionHistory.PointVersion> pointVersions(
            @Param("id") String id, @Param("pointId") String pointId, @Param("incarnation") String incarnation);

    long deviceRevision(@Param("id") String id);
    long profileRevision(@Param("id") String id);
    long settingRevision(@Param("key") String key);
    long snapshotRevision(@Param("source") String source, @Param("id") String id,
                          @Param("version") String version);

    int insertRevision(@Param("type") String type, @Param("id") String id,
                       @Param("operation") String operation, @Param("createdAt") Instant createdAt);
    long lastInsertRevision();

    DeviceRow findDevice(@Param("id") String id);
    List<DeviceRow> listDevices();
    StoredDeviceSummary findDeviceSummary(@Param("id") String id);
    List<StoredDeviceSummary> listDeviceSummaries();
    ConnectionConfiguration findDeviceConnection(@Param("id") String id);
    List<PointConfiguration> listDevicePoints(@Param("id") String id);
    List<PointOwner> findPointOwners(@Param("pointIds") Collection<String> pointIds);

    ProtocolProfile findProtocolProfile(@Param("id") String id);
    List<ProtocolProfile> listProtocolProfiles();
    GatewaySetting findGatewaySetting(@Param("key") String key);
    List<GatewaySetting> listGatewaySettings();
    RemoteSnapshot findRemoteSnapshot(@Param("source") String source, @Param("id") String id,
                                      @Param("version") String version);
    List<RemoteSnapshot> listRemoteSnapshots(@Param("source") String source);
    long latestRemoteWriteRevision(@Param("source") String source, @Param("id") String id);
    long currentRevision();
    List<ConfigurationRevision> listRevisions(@Param("after") long after, @Param("limit") int limit);
    MigrationRecord findMigration(@Param("id") String id);
    List<MigrationRecord> listMigrations();

    int insertDevice(@Param("config") com.wangbin.collector.core.config.persistence.DeviceConfiguration config,
                     @Param("revision") long revision);
    int updateDevice(@Param("config") com.wangbin.collector.core.config.persistence.DeviceConfiguration config,
                     @Param("revision") long revision);
    int deleteConnections(@Param("id") String id);
    int deletePoints(@Param("id") String id);
    int insertConnection(@Param("config") ConnectionConfiguration config);
    int insertPoint(@Param("point") PointConfiguration point, @Param("code") String code);
    int deleteDevice(@Param("id") String id);
    int insertProtocolProfile(@Param("id") String id, @Param("protocol") String protocol,
                              @Param("json") String json, @Param("revision") long revision);
    int updateProtocolProfile(@Param("id") String id, @Param("protocol") String protocol,
                              @Param("json") String json, @Param("revision") long revision);
    int deleteProtocolProfile(@Param("id") String id);
    int insertGatewaySetting(@Param("key") String key, @Param("json") String json,
                             @Param("revision") long revision);
    int updateGatewaySetting(@Param("key") String key, @Param("json") String json,
                             @Param("revision") long revision);
    int deleteGatewaySetting(@Param("key") String key);
    int insertRemoteSnapshot(@Param("source") String source, @Param("id") String id,
                             @Param("version") String version, @Param("json") String json,
                             @Param("revision") long revision);
    int updateRemoteSnapshot(@Param("source") String source, @Param("id") String id,
                             @Param("version") String version, @Param("json") String json,
                             @Param("revision") long revision);
    int deleteRemoteSnapshot(@Param("source") String source, @Param("id") String id,
                             @Param("version") String version);
    int insertMigration(@Param("record") MigrationRecord record);
}
