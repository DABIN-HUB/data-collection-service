package com.wangbin.collector.api.application;

import com.wangbin.collector.core.config.persistence.ConfigurationConflictException;
import com.wangbin.collector.core.config.persistence.ProjectCatalog;
import com.wangbin.collector.core.config.persistence.ProjectTemplate;
import com.wangbin.collector.core.config.persistence.SqliteConfigService;
import com.wangbin.collector.core.config.protocol.ProtocolAddressingMode;
import com.wangbin.collector.core.config.protocol.ProtocolSchema;
import com.wangbin.collector.core.config.protocol.ProtocolSchemaService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** 项目目录和可移植模板只操作管理数据，实例必须另行通过本地新增接口显式保存。 */
@Service
@RequiredArgsConstructor
public class ProjectCatalogApplicationService {
    /** 点表模板不沿用设备采集周期，使用编辑器基础周期。 */
    private static final long DEFAULT_INTERVAL_MS = 1000L;
    private final ObjectProvider<SqliteConfigService> storage;
    private final ProtocolSchemaService protocols;

    public record Extraction(String baseRevision, ProjectTemplate.Kind kind, String sourceId, String name, String model) { }
    public record Publication(String baseRevision, ProjectCatalog.Selection previous, String document) { }
    public record Disable(String baseRevision, ProjectCatalog.Selection selection) { }
    public record Portable(String document, String incompatible) { }
    public record Detail(ProjectCatalog.Outline outline, Portable portable) { }
    public record TargetCheck(String baseRevision, ProjectCatalog.Target target) { }
    public record TargetResult(String deviceId, String revision, boolean occupied) { }

    /** 只读占用预检，不预留名称或地址。实际新建仍须通过配置审阅和新增修订条件。 */
    public TargetResult checkTarget(TargetCheck request) {
        ProjectCatalog.Target target = request == null ? null : request.target();
        validateTarget(target);
        if (protocols.getSchema(target.protocol())
                .filter(schema -> schema.isImplemented() && schema.getProtocol().equals(target.protocol())).isEmpty()) {
            throw new IllegalArgumentException("实例协议不可用");
        }
        boolean occupied = read(catalog -> catalog.targetOccupied(request.baseRevision(), target));
        return new TargetResult(target.deviceId(), request.baseRevision(), occupied);
    }

    static void validateTarget(ProjectCatalog.Target target) {
        if (target == null || !validText(target.deviceId(), 128) || !validText(target.deviceName(), 128)
                || !validText(target.protocol(), 64)
                || !optionalText(target.host(), 255) || !optionalText(target.serialPort(), 255)
                || !optionalText(target.url(), 2048) || !optionalText(target.station(), 128)
                || !optionalText(target.productKey(), 128) || !optionalText(target.cloudName(), 128)
                || target.productKey().isEmpty() != target.cloudName().isEmpty()
                || !target.serialPort().isEmpty() && (!target.url().isEmpty() || !target.host().isEmpty())
                || target.url().matches(".*[@?#=\\s].*") || target.host().matches(".*[@?#=/\\s].*")
                || target.serialPort().matches(".*[@?#=].*")
                || target.port() != null && (target.port() < 1 || target.port() > 65535)
                || target.host().isEmpty() && target.serialPort().isEmpty() && target.url().isEmpty()) {
            throw new IllegalArgumentException("请核对实例身份与目标参数");
        }
    }

    private static boolean optionalText(String text, int max) {
        return "".equals(text) || validText(text, max);
    }

    private static boolean validText(String text, int max) {
        return text != null && !text.isBlank() && text.length() <= max && !text.contains("******") && text.equals(text.strip())
                && text.chars().noneMatch(Character::isISOControl);
    }

    public ProjectCatalog.Directory directory() {
        return read(ProjectCatalog::directory);
    }

    public ProjectCatalog.Receipt saveGroup(ProjectCatalog.GroupEdit edit) {
        return write(catalog -> catalog.saveGroup(edit));
    }

    public ProjectCatalog.Receipt assign(ProjectCatalog.Assignment assignment) {
        return write(catalog -> catalog.assign(assignment));
    }

    public ProjectCatalog.Migration preview(ProjectCatalog.Removal removal) {
        return read(catalog -> catalog.preview(removal));
    }

    public ProjectCatalog.Receipt remove(ProjectCatalog.Migration confirmation) {
        return write(catalog -> catalog.remove(confirmation));
    }

    public ProjectCatalog.Library library() {
        return read(ProjectCatalog::library);
    }

    public Detail detail(ProjectCatalog.Selection selection) {
        ProjectCatalog.Version version = read(catalog -> catalog.version(selection));
        return new Detail(version.outline(), portable(version.definition()));
    }

    public ProjectCatalog.Receipt disable(Disable request) {
        return write(catalog -> catalog.disable(request.baseRevision(), request.selection()));
    }

    public ProjectCatalog.Receipt publish(Publication request) {
        ProjectTemplate definition = ProjectTemplate.parse(request.document());
        if (!compatibility(definition).isEmpty()) throw new IllegalArgumentException("当前协议或点位类型不兼容");
        return write(catalog -> catalog.publish(request.baseRevision(), request.previous(), definition));
    }

    public Portable inspect(String document) {
        return portable(ProjectTemplate.parse(document));
    }

    private Portable portable(ProjectTemplate definition) {
        // 历史格式 1 曾允许纯数字主题。不可直接回显或导出原值，也不原地改写已发布版本。
        String reason = compatibility(definition);
        if (reason.isEmpty()) return new Portable(definition.serialize(), reason);
        List<ProjectTemplate.Profile> safe = definition.profiles().stream().map(profile -> {
            ProtocolSchema schema = protocols.getSchema(profile.protocol()).orElse(null);
            return new ProjectTemplate.Profile(profile.path(), profile.protocol(), profile.interval(),
                    portableFields(schema, profile.points()));
        }).toList();
        return new Portable(new ProjectTemplate(definition.format(), definition.kind(), definition.name(),
                definition.model(), safe).serialize(), reason);
    }

    private static boolean numericAddress(ProtocolSchema schema) {
        return schema != null && schema.getCapabilityMatrix() != null
                && schema.getCapabilityMatrix().addressingMode() == ProtocolAddressingMode.NUMERIC;
    }

    private static List<ProjectCatalog.Field> portableFields(ProtocolSchema schema, List<ProjectCatalog.Field> points) {
        boolean numeric = numericAddress(schema);
        return points.stream().map(field -> new ProjectCatalog.Field(field.pointCode(), field.pointName(),
                numeric ? ProjectTemplate.address(field.address()) : "", field.dataType(), field.unit(),
                field.scalingFactor(), field.offset())).toList();
    }

    private String compatibility(ProjectTemplate definition) {
        int index = 0;
        for (ProjectTemplate.Profile profile : definition.profiles()) {
            String prefix = "设备 " + ++index + "：";
            ProtocolSchema schema = protocols.getSchema(profile.protocol()).orElse(null);
            if (schema == null || !schema.isImplemented() || !profile.protocol().equals(schema.getProtocol())) {
                return prefix + "协议未注册、不可用或编码已变更";
            }
            if (schema.getConnectionFields() == null || schema.getConnectionFields().isEmpty()) {
                return prefix + "缺少连接字段，不能核对实例目标";
            }
            int row = 0;
            for (ProjectCatalog.Field field : profile.points()) {
                row++;
                if (!field.address().isEmpty() && !numericAddress(schema)) {
                    return prefix + "第 " + row + " 行地址不允许复用，已清空；请检查后发布新版本，在设备中重填目标";
                }
                if (!schema.getDataTypes().contains(field.dataType())) {
                    return prefix + "第 " + row + " 个点位类型不在当前协议清单中";
                }
            }
        }
        return "";
    }

    /** 提取在同一个只读快照完成；不接受客户端提供成员集合或整包配置。 */
    public Portable extract(Extraction request) {
        if (request.kind() == null || request.sourceId() == null || request.sourceId().isBlank()) {
            throw new IllegalArgumentException("请选择提取来源");
        }
        ProjectTemplate template = read(catalog -> {
            ProjectCatalog.Directory view = catalog.directory();
            if (!view.revision().equals(request.baseRevision())) throw new ConfigurationConflictException();
            Map<String, ProjectCatalog.Group> groups = new HashMap<>();
            view.groups().forEach(group -> groups.put(group.groupId(), group));
            List<ProjectTemplate.Profile> profiles = new ArrayList<>();
            int remaining = ProjectTemplate.MAX_POINTS;
            for (ProjectCatalog.Member member : view.members()) {
                List<String> path = List.of();
                if (request.kind() == ProjectTemplate.Kind.PROJECT) {
                    path = relativePath(member.groupId(), request.sourceId(), groups);
                    if (path.isEmpty()) continue;
                } else if (!member.deviceId().equals(request.sourceId())) {
                    continue;
                }
                ProjectCatalog.Source source = catalog.source(member.deviceId());
                remaining -= source.pointCount();
                if (remaining < 0 || profiles.size() >= ProjectTemplate.MAX_PROFILES) {
                    throw new IllegalArgumentException("请缩小提取范围");
                }
                ProtocolSchema schema = protocols.getSchema(source.protocol()).orElseThrow(IllegalArgumentException::new);
                List<ProjectCatalog.Field> fields = portableFields(schema, catalog.fields(member.deviceId()));
                long interval = request.kind() == ProjectTemplate.Kind.POINTS || source.interval() == null
                        ? DEFAULT_INTERVAL_MS : source.interval();
                profiles.add(new ProjectTemplate.Profile(path, schema.getProtocol(), interval, fields));
            }
            return new ProjectTemplate(ProjectTemplate.FORMAT, request.kind(), request.name(), request.model(), profiles);
        });
        return portable(template);
    }

    private static List<String> relativePath(String id, String root, Map<String, ProjectCatalog.Group> groups) {
        List<String> path = new ArrayList<>();
        while (id != null) {
            ProjectCatalog.Group group = groups.get(id);
            path.add(group.name());
            if (id.equals(root)) {
                Collections.reverse(path);
                return path;
            }
            id = group.parentId();
        }
        return List.of();
    }

    private <T> T read(Function<ProjectCatalog, T> action) {
        return store().catalog(false, action);
    }

    private <T> T write(Function<ProjectCatalog, T> action) {
        return store().catalog(true, action);
    }

    private SqliteConfigService store() {
        SqliteConfigService service = storage.getIfAvailable();
        if (service == null) throw new IllegalStateException("配置库不可用");
        return service;
    }
}
