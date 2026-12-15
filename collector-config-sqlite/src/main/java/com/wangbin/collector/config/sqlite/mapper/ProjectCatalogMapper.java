package com.wangbin.collector.config.sqlite.mapper;

import com.wangbin.collector.core.config.persistence.ProjectCatalog.Field;
import com.wangbin.collector.core.config.persistence.ProjectCatalog.Group;
import com.wangbin.collector.core.config.persistence.ProjectCatalog.Member;
import com.wangbin.collector.core.config.persistence.ProjectCatalog.Outline;
import com.wangbin.collector.core.config.persistence.ProjectCatalog.Selection;
import com.wangbin.collector.core.config.persistence.ProjectCatalog.Source;
import com.wangbin.collector.core.config.persistence.ProjectCatalog.Target;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/** 在现有配置 Mapper 的命名空间内注册。结果列顺序与不可变记录构造参数一致。 */
public interface ProjectCatalogMapper {
    /** 只接收持久的本地临时设备，不沿用远端同名设备归属。 */
    String LOCAL = "json_extract(d.device_json,'$.configSource')='local' AND json_type(d.device_json,'$.temporaryConfig')='true'";
    /** 仅提取时加强归属校验，不改变分组成员口径。身份别名按持久化编解码契约核实。 */
    String TEMPLATE_LOCAL = LOCAL + " " + """
            AND (json_extract(d.device_json,'$.sourceScope') IS NULL OR json_extract(d.device_json,'$.sourceScope')='local:default')
            AND (json_type(d.device_json,'$.deviceId')='text' OR json_type(d.device_json,'$.id')='text')
            AND (json_type(d.device_json,'$.deviceId') IS NULL OR (json_type(d.device_json,'$.deviceId')='text'
                 AND json_extract(d.device_json,'$.deviceId')=d.device_id))
            AND (json_type(d.device_json,'$.id') IS NULL OR (json_type(d.device_json,'$.id')='text'
                 AND json_extract(d.device_json,'$.id')=d.device_id))
            """;
    /** 历史版本可阅读，不允许替代最新版本激活。 */
    String OUTLINE = """
            SELECT t.template_id, t.version, t.name, t.protocol, t.model, t.active,
                   NOT EXISTS(SELECT 1 FROM dc_config_template n WHERE n.template_id=t.template_id AND n.version>t.version) AS latest
            FROM dc_config_template t
            """;

    @Select("SELECT COALESCE(MAX(revision),0) FROM dc_config_revision")
    long catalogRevision();

    @Select("SELECT group_id,parent_id,name,sort_order FROM dc_project_group ORDER BY sort_order,name,group_id")
    List<Group> projectGroups();

    @Select("SELECT d.device_id,m.group_id FROM dc_device d LEFT JOIN dc_group_member m ON d.device_id=m.device_id WHERE "
            + LOCAL + " ORDER BY d.device_id")
    List<Member> projectMembers();

    @Select("SELECT COUNT(*) FROM dc_group_member")
    long linkedMembers();

    @Insert("INSERT INTO dc_project_group(group_id,parent_id,name,sort_order,revision) VALUES(#{g.groupId},#{g.parentId},#{g.name},#{g.sortOrder},#{revision})")
    int addGroup(@Param("g") Group group, @Param("revision") long revision);

    @Update("UPDATE dc_project_group SET parent_id=#{g.parentId},name=#{g.name},sort_order=#{g.sortOrder},revision=#{revision} WHERE group_id=#{g.groupId}")
    int editGroup(@Param("g") Group group, @Param("revision") long revision);

    @Delete("DELETE FROM dc_project_group WHERE group_id=#{id}")
    int removeGroup(@Param("id") String id);

    @Insert("""
            INSERT INTO dc_group_member(device_id,group_id,revision) VALUES(#{device},#{target},#{revision})
            ON CONFLICT(device_id) DO UPDATE SET group_id=excluded.group_id,revision=excluded.revision
            """)
    int linkMember(@Param("device") String deviceId, @Param("target") String targetId, @Param("revision") long revision);

    @Delete("DELETE FROM dc_group_member WHERE device_id=#{device}")
    int unlinkMember(@Param("device") String deviceId);

    /** 只返回占用标志。全库检查包含停采和远端设备，不将已有目标返回到模板客户端。 */
    @Select("""
            SELECT EXISTS (
              SELECT 1 FROM dc_device d LEFT JOIN (
                SELECT device_id, connection_json, json_extract(connection_json,'$.extJson') AS ext
                FROM dc_device_connection
              ) c ON c.device_id=d.device_id
              WHERE d.device_id=#{t.deviceId}
                 OR trim(json_extract(d.device_json,'$.deviceName'))=#{t.deviceName} COLLATE NOCASE
                 OR (#{t.productKey}<>'' AND json_extract(d.device_json,'$.cloudTarget.productKey')=#{t.productKey}
                     AND json_extract(d.device_json,'$.cloudTarget.deviceName')=#{t.cloudName})
                 OR (COALESCE(json_extract(d.device_json,'$.protocolType'),json_extract(d.device_json,'$.connectionType'))=#{t.protocol}
                     AND COALESCE(CAST(COALESCE(NULLIF(json_extract(c.ext,'$.slaveId'),''),
                         NULLIF(json_extract(c.ext,'$.unitId'),''),NULLIF(json_extract(c.ext,'$.stationId'),''),
                         NULLIF(json_extract(c.ext,'$.stationNo'),''),NULLIF(json_extract(c.ext,'$.commonAddress'),''),
                         NULLIF(json_extract(c.ext,'$.meterAddress'),''),NULLIF(json_extract(c.ext,'$.remoteDeviceInstance'),''),
                         NULLIF(json_extract(c.ext,'$.plcNode'),''),NULLIF(json_extract(c.ext,'$.slot'),''),
                         NULLIF(json_extract(c.ext,'$.linkAddress'),''),NULLIF(json_extract(c.ext,'$.targetAmsNetId'),'')) AS TEXT),'')=#{t.station}
                     AND ((#{t.host}<>'' AND COALESCE(NULLIF(json_extract(c.connection_json,'$.host'),''),
                              NULLIF(json_extract(c.ext,'$.endpointHost'),''),json_extract(d.device_json,'$.ipAddress'))=#{t.host} COLLATE NOCASE
                           AND CAST(COALESCE(json_extract(c.connection_json,'$.port'),NULLIF(json_extract(c.ext,'$.endpointPort'),''),
                                        json_extract(d.device_json,'$.port')) AS INTEGER) IS #{t.port})
                       OR (#{t.serialPort}<>'' AND NULLIF(json_extract(c.ext,'$.serialPort'),'')=#{t.serialPort} COLLATE NOCASE)
                       OR (#{t.url}<>'' AND #{t.url} IN (json_extract(c.connection_json,'$.url'),
                              NULLIF(json_extract(c.ext,'$.endpointUrl'),''),NULLIF(json_extract(c.ext,'$.endpoint'),''),
                              NULLIF(json_extract(c.ext,'$.brokerUrl'),''),NULLIF(json_extract(c.ext,'$.bridgeBaseUrl'),''),
                              NULLIF(json_extract(c.ext,'$.plc4xConnectionString'),'')))))
            )
            """)
    boolean templateTargetOccupied(@Param("t") Target target);

    @Select("""
            SELECT COALESCE(json_extract(d.device_json,'$.protocolType'),json_extract(d.device_json,'$.connectionType')) AS protocol,
                   json_extract(d.device_json,'$.collectionInterval') AS interval,
                   (SELECT COUNT(*) FROM dc_device_point p WHERE p.device_id=d.device_id) AS point_count
            FROM dc_device d WHERE d.device_id=#{id}
              AND NOT EXISTS(SELECT 1 FROM dc_device_connection c WHERE c.device_id=d.device_id
                             AND (json_type(c.connection_json,'$.deviceId') IS NOT 'text'
                                  OR json_extract(c.connection_json,'$.deviceId') IS NOT d.device_id)) AND
            """ + TEMPLATE_LOCAL)
    Source templateSource(@Param("id") String id);

    @Select("""
            SELECT json_extract(p.point_json,'$.pointCode') AS point_code,json_extract(p.point_json,'$.pointName') AS point_name,
                   json_extract(p.point_json,'$.address') AS address,json_extract(p.point_json,'$.dataType') AS data_type,
                   json_extract(p.point_json,'$.unit') AS unit,json_extract(p.point_json,'$.scalingFactor') AS scaling_factor,
                   json_extract(p.point_json,'$.offset') AS point_offset
            FROM dc_device_point p JOIN dc_device d ON d.device_id=p.device_id WHERE p.device_id=#{id}
              AND json_type(p.point_json,'$.deviceId')='text' AND json_type(p.point_json,'$.pointId')='text'
              AND json_extract(p.point_json,'$.deviceId')=d.device_id AND json_extract(p.point_json,'$.pointId')=p.point_id
              AND trim(p.point_id)<>'' AND trim(p.point_id)=p.point_id AND
            """ + TEMPLATE_LOCAL + " ORDER BY p.sort_order LIMIT 5001")
    List<Field> templateFields(@Param("id") String id);

    @Select(OUTLINE + " ORDER BY t.revision DESC,t.template_id,t.version DESC")
    List<Outline> templateVersions();

    @Select(OUTLINE + " WHERE t.template_id=#{s.templateId} AND t.version=#{s.version}")
    Outline templateOutline(@Param("s") Selection selection);

    @Select("SELECT definition_json FROM dc_config_template WHERE template_id=#{s.templateId} AND version=#{s.version}")
    String templateContent(@Param("s") Selection selection);

    @Insert("""
            INSERT INTO dc_config_template(template_id,version,name,protocol,model,active,definition_json,revision)
            VALUES(#{t.templateId},#{t.version},#{t.name},#{t.protocol},#{t.model},1,#{json},#{revision})
            """)
    int appendTemplate(@Param("t") Outline outline, @Param("json") String json, @Param("revision") long revision);

    @Update("UPDATE dc_config_template SET active=0,revision=#{revision} WHERE template_id=#{s.templateId} AND version=#{s.version} AND active=1")
    int deactivateTemplate(@Param("s") Selection selection, @Param("revision") long revision);
}
