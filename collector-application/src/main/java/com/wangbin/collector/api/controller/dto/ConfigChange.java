package com.wangbin.collector.api.controller.dto;

import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.domain.entity.DeviceConnection;
import com.wangbin.collector.common.domain.entity.DeviceInfo;
import com.wangbin.collector.core.config.persistence.DeviceVersionHistory.Version;

import java.util.List;

/** 独立编辑契约，不向导入导出格式添加令牌或秘密。历史回退只提交目标修订。 */
public final class ConfigChange {
    private ConfigChange() { }

    public enum Kind { CREATE, TEMPLATE_CREATE, LOCAL, BUNDLE, RESTORE }
    public enum Operation { ADD, REMOVE, MODIFY }
    public enum Interruption { POSSIBLE, UNKNOWN, UNCHANGED }

    public record Request(Kind kind, Long baseRevision, Long baseVersion, Long targetRevision,
                          DeviceInfo device, DeviceConnection connection, List<DataPoint> points,
                          boolean startAfterSave, boolean replaceAll, Confirmation confirmation, String catalogRevision) {
        @Override public String toString() { return "Request[已隐藏配置]"; }
    }

    public record Confirmation(String ticket, long expiresAt, boolean risksAccepted, boolean keepIdentity) {
        @Override public String toString() { return "Confirmation[已隐藏确认]"; }
    }

    public record History(String deviceId, long baseRevision, long configVersion, List<Version> versions) { }

    /** 仅对非敏感的物理量和采集参数展示原值；扩展只返回结构路径。 */
    public record Field(String pointId, String path, Operation operation, String before, String after,
                        boolean physical) { }

    public record Impact(int added, int removed, int modified, int physicalChanges,
                         int alarmLinks, int reportLinks, boolean connectionRebuild, boolean cycleChanged,
                         boolean cloudChanged, boolean replaceAll, boolean reordered, Interruption interruption,
                         List<String> identityConflicts, List<Field> fields, boolean truncated, boolean maskedValue) { }

    public record Preview(String deviceId, String configSource, Kind kind, long baseRevision, long configVersion,
                          Long targetRevision, Impact impact, boolean changed, boolean confirmationRequired,
                          String blockedReason, String ticket, Long expiresAt) {
        @Override public String toString() { return "Preview[已隐藏确认]"; }
    }

    public record SemanticBoundary(long revision, long savedAt, Long effectiveAt, String previousUnit,
                                   String unit, String status, List<String> fields) { }
    /** 一次有证据的实际应用；兼容修订可共享一个语义段，但每个源修订都必须独立核对。 */
    public record AppliedRevision(long revision, long savedAt, long effectiveAt, long boundaryRevision,
                                  String protocol, String unit) { }
    public record Semantics(String deviceId, String pointId, long baseRevision, String incarnation,
                            boolean startsAtCreation, List<SemanticBoundary> boundaries, List<AppliedRevision> applied) { }
}
