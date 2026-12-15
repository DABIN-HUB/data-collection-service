package com.wangbin.collector.core.config.persistence;

import java.util.List;

/** 仅限 SQLite 当前事务的目录操作。修订为配置库游标，绝非设备修订或运行代次。 */
public interface ProjectCatalog {
    record Group(String groupId, String parentId, String name, int sortOrder) { }
    record Member(String deviceId, String groupId) { }
    record Directory(String revision, List<Group> groups, List<Member> members) { }
    record GroupEdit(String baseRevision, String groupId, String parentId, String name, Integer sortOrder) { }
    /** 空字符串明确表示未分组，缺失的目标不等同于解除关联。 */
    record Assignment(String baseRevision, String targetId, List<String> deviceIds) { }
    record Removal(String baseRevision, String groupId, String targetId) { }
    record Migration(Removal removal, List<String> deviceIds) { }
    record Receipt(String id, String revision) { }

    Directory directory();
    Receipt saveGroup(GroupEdit edit);
    Receipt assign(Assignment assignment);
    Migration preview(Removal removal);
    Receipt remove(Migration confirmation);

    /** 只投影模板需要的字段，不传输连接、扩展、告警、云映射和本地身份。 */
    record Source(String protocol, Long interval, int pointCount) { }
    record Field(String pointCode, String pointName, String address, String dataType,
                 String unit, Double scalingFactor, Double offset) { }
    record Outline(String templateId, int version, String name, String protocol, String model,
                   boolean active, boolean latest) { }
    record Library(String revision, List<Outline> versions) { }
    record Selection(String templateId, int version) { }
    record Version(Outline outline, ProjectTemplate definition) { }
    /** 实例预检仅用连接定位字段，不接收整包、密钥或点表。 */
    record Target(String deviceId, String deviceName, String protocol, String host, Integer port,
                  String url, String serialPort, String station, String productKey, String cloudName) {
        @Override public String toString() { return "Target[已隐藏目标]"; }
    }

    boolean targetOccupied(String baseRevision, Target target);
    Source source(String deviceId);
    List<Field> fields(String deviceId);
    Library library();
    Version version(Selection selection);
    Receipt publish(String baseRevision, Selection previous, ProjectTemplate definition);
    Receipt disable(String baseRevision, Selection selection);
}
