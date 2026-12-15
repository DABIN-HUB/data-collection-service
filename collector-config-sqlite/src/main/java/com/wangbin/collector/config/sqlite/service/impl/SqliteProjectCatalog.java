package com.wangbin.collector.config.sqlite.service.impl;

import com.wangbin.collector.config.sqlite.mapper.ProjectCatalogMapper;
import com.wangbin.collector.core.config.persistence.ConfigurationConflictException;
import com.wangbin.collector.core.config.persistence.ProjectCatalog;
import com.wangbin.collector.core.config.persistence.ProjectTemplate;

import java.text.Normalizer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** 事务内的目录视图。全库游标同时覆盖删除、成员级联移除、设备重建和项目提取。 */
public final class SqliteProjectCatalog implements ProjectCatalog {
    /** 分组层级依次为项目、区域、车间、产线，不允许移动时隐式变更类型。 */
    private static final int MAX_DEPTH = 4;
    /** 一次人工分配的本地设备上限。 */
    private static final int MAX_ASSIGNMENTS = 500;

    @FunctionalInterface
    public interface Revision {
        long record(String type, String id, String operation);
    }

    private final ProjectCatalogMapper mapper;
    private final Runnable ensureReadable;
    private final Runnable ensureWritable;
    private final Revision audit;

    public SqliteProjectCatalog(ProjectCatalogMapper mapper, Runnable ensureReadable, Runnable ensureWritable, Revision audit) {
        this.mapper = mapper;
        this.ensureReadable = ensureReadable;
        this.ensureWritable = ensureWritable;
        this.audit = audit;
    }

    @Override
    public Directory directory() {
        ensureReadable.run();
        List<Group> groups = List.copyOf(mapper.projectGroups());
        Map<String, Group> index = index(groups);
        List<Member> members = List.copyOf(mapper.projectMembers());
        long linked = 0;
        for (Member member : members) {
            if (member.groupId() == null) continue;
            if (!index.containsKey(member.groupId())) throw new IllegalStateException("设备分组无法核实");
            linked++;
        }
        if (linked != mapper.linkedMembers()) throw new IllegalStateException("分组成员来源无法核实");
        return new Directory(revision(), groups, members);
    }

    private static Map<String, Group> index(List<Group> groups) {
        var byId = new HashMap<String, Group>();
        var names = new HashMap<String, HashSet<String>>();
        for (Group group : groups) {
            if (group.groupId() == null || group.groupId().isBlank() || byId.put(group.groupId(), group) != null) {
                throw new IllegalStateException("分组身份无效");
            }
            String key = Normalizer.normalize(group.name(), Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT);
            if (key.isEmpty() || !names.computeIfAbsent(group.parentId(), ignored -> new HashSet<>()).add(key)) {
                throw new IllegalArgumentException("同一层级下名称为空或重复");
            }
        }
        for (Group group : groups) depth(group.groupId(), byId);
        return byId;
    }

    private static int depth(String id, Map<String, Group> byId) {
        int depth = 0;
        while (id != null) {
            Group current = byId.get(id);
            if (current == null || ++depth > MAX_DEPTH) throw new IllegalArgumentException("分组不存在、成环或超出四级");
            id = current.parentId();
        }
        return depth;
    }

    @Override
    public Receipt saveGroup(GroupEdit edit) {
        ensureWritable.run();
        require(edit != null && edit.groupId() != null && edit.parentId() != null && edit.name() != null
                && edit.sortOrder() != null && edit.sortOrder() >= 0);
        expect(edit.baseRevision());
        boolean create = edit.groupId().isEmpty();
        String id = create ? UUID.randomUUID().toString() : edit.groupId();
        String name = edit.name().strip();
        require(!name.isEmpty() && name.length() <= 80 && name.chars().noneMatch(Character::isISOControl));
        Map<String, Group> groups = index(mapper.projectGroups());
        int before = create ? 0 : depth(id, groups);
        Group next = new Group(id, edit.parentId().isEmpty() ? null : edit.parentId(), name, edit.sortOrder());
        Group previous = groups.put(id, next);
        if (!create && depth(id, groups) != before) throw new IllegalArgumentException("移动需保持原有层级");
        index(List.copyOf(groups.values()));
        if (next.equals(previous)) return new Receipt(id, edit.baseRevision());
        long rev = audit.record("PROJECT_GROUP", id, create ? "CREATE" : "UPDATE");
        changed(create ? mapper.addGroup(next, rev) : mapper.editGroup(next, rev));
        return new Receipt(id, Long.toString(rev));
    }

    @Override
    public Receipt assign(Assignment assignment) {
        ensureWritable.run();
        require(assignment != null && assignment.deviceIds() != null && !assignment.deviceIds().isEmpty()
                && assignment.deviceIds().size() <= MAX_ASSIGNMENTS);
        expect(assignment.baseRevision());
        Directory current = directory();
        String target = assignment.targetId();
        checkTarget(target, current);
        var byDevice = new HashMap<String, Member>();
        for (Member member : current.members()) byDevice.put(member.deviceId(), member);
        var modified = new java.util.ArrayList<String>();
        for (String id : assignment.deviceIds()) {
            Member existing = byDevice.remove(id);
            require(existing != null);
            if (!target.equals(Objects.toString(existing.groupId(), ""))) modified.add(id);
        }
        if (modified.isEmpty()) return new Receipt(target, current.revision());
        long rev = audit.record("GROUP_MEMBER", target.isEmpty() ? "UNGROUPED" : target, "UPDATE");
        move(modified, target, rev);
        return new Receipt(target, Long.toString(rev));
    }

    private void move(List<String> devices, String target, long rev) {
        for (String device : devices) {
            changed(target.isEmpty() ? mapper.unlinkMember(device) : mapper.linkMember(device, target, rev));
        }
    }

    private static void checkTarget(String target, Directory current) {
        require(target != null && (target.isEmpty() || current.groups().stream().anyMatch(g -> target.equals(g.groupId()))));
    }

    @Override
    public Migration preview(Removal removal) {
        ensureReadable.run();
        require(removal != null && removal.groupId() != null && !removal.groupId().isEmpty()
                && !removal.groupId().equals(removal.targetId()));
        expect(removal.baseRevision());
        Directory current = directory();
        checkTarget(removal.groupId(), current);
        checkTarget(removal.targetId(), current);
        if (current.groups().stream().anyMatch(g -> removal.groupId().equals(g.parentId()))) {
            throw new IllegalArgumentException("请先移动或删除子分组");
        }
        return new Migration(removal, current.members().stream().filter(m -> removal.groupId().equals(m.groupId()))
                .map(Member::deviceId).toList());
    }

    @Override
    public Receipt remove(Migration confirmation) {
        ensureWritable.run();
        require(confirmation != null);
        Removal removal = confirmation.removal();
        Migration actual = preview(removal);
        if (!actual.equals(confirmation)) throw new ConfigurationConflictException();
        long rev = audit.record("PROJECT_GROUP", removal.groupId(), "DELETE");
        move(actual.deviceIds(), removal.targetId(), rev);
        changed(mapper.removeGroup(removal.groupId()));
        return new Receipt(removal.groupId(), Long.toString(rev));
    }

    @Override
    public boolean targetOccupied(String baseRevision, Target target) {
        ensureReadable.run();
        expect(baseRevision);
        return mapper.templateTargetOccupied(target);
    }

    @Override
    public Source source(String deviceId) {
        ensureReadable.run();
        Source source = mapper.templateSource(deviceId);
        require(source != null);
        return source;
    }

    @Override
    public List<Field> fields(String deviceId) {
        ensureReadable.run();
        Source info = source(deviceId);
        require(info.pointCount() <= ProjectTemplate.MAX_POINTS);
        List<Field> fields = mapper.templateFields(deviceId);
        require(fields.size() == info.pointCount() && fields.stream().noneMatch(Objects::isNull));
        return List.copyOf(fields);
    }

    @Override
    public Library library() {
        ensureReadable.run();
        return new Library(revision(), List.copyOf(mapper.templateVersions()));
    }

    @Override
    public Version version(Selection selection) {
        ensureReadable.run();
        Outline outline = outline(selection);
        ProjectTemplate definition = ProjectTemplate.parse(mapper.templateContent(selection));
        require(definition.name().equals(outline.name()) && definition.protocolSummary().equals(outline.protocol())
                && definition.model().equals(outline.model()));
        return new Version(outline, definition);
    }

    private Outline outline(Selection selection) {
        require(selection != null && selection.templateId() != null && selection.version() > 0);
        Outline current = mapper.templateOutline(selection);
        if (current == null) throw new ConfigurationConflictException();
        return current;
    }

    @Override
    public Receipt publish(String baseRevision, Selection previous, ProjectTemplate definition) {
        ensureWritable.run();
        expect(baseRevision);
        require(definition != null);
        String json = definition.serialize();
        String id = previous == null ? UUID.randomUUID().toString() : previous.templateId();
        Outline old = previous == null ? null : outline(previous);
        if (old != null && !old.latest()) throw new ConfigurationConflictException();
        int next = old == null ? 1 : Math.incrementExact(old.version());
        Outline head = new Outline(id, next, definition.name(), definition.protocolSummary(), definition.model(), true, true);
        long rev = audit.record("CONFIG_TEMPLATE", id, previous == null ? "CREATE" : "UPDATE");
        if (old != null && old.active()) changed(mapper.deactivateTemplate(previous, rev));
        changed(mapper.appendTemplate(head, json, rev));
        return new Receipt(id, Long.toString(rev));
    }

    @Override
    public Receipt disable(String baseRevision, Selection selection) {
        ensureWritable.run();
        expect(baseRevision);
        Outline current = outline(selection);
        if (!current.latest() || !current.active()) throw new ConfigurationConflictException();
        long rev = audit.record("TEMPLATE_DISABLE", current.templateId(), "UPDATE");
        changed(mapper.deactivateTemplate(selection, rev));
        return new Receipt(current.templateId(), Long.toString(rev));
    }

    private String revision() {
        return Long.toString(mapper.catalogRevision());
    }

    private void expect(String expected) {
        require(expected != null);
        if (!revision().equals(expected)) throw new ConfigurationConflictException();
    }

    private static void require(boolean condition) {
        if (!condition) throw new IllegalArgumentException("请核对分组、设备归属和模板参数");
    }

    private static void changed(int count) {
        if (count != 1) throw new IllegalStateException("目录写入数量不一致");
    }
}
