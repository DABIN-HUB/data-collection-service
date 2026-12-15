package com.wangbin.collector.api.application;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.wangbin.collector.api.application.ConfigImpactAnalysis.Document;
import com.wangbin.collector.api.controller.dto.ConfigChange.*;
import com.wangbin.collector.api.controller.dto.LocalDeviceConfigResponse;
import com.wangbin.collector.api.exception.ConfigApiException;
import com.wangbin.collector.common.web.result.ApiResult;
import com.wangbin.collector.core.collector.scheduler.DeviceLifecycleCoordinator;
import com.wangbin.collector.core.config.manager.ConfigManager;
import com.wangbin.collector.core.config.manager.ConfigManager.LocalChange;
import com.wangbin.collector.core.config.manager.ConfigVersionConflictException;
import com.wangbin.collector.core.config.model.DeviceContext;
import com.wangbin.collector.core.config.persistence.*;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;

import static com.wangbin.collector.api.application.ConfigImpactAnalysis.document;

/** 版本只引用配置库真实修订。预览无缓存，提交重建候选并由原管理器作最终事务裁决。 */
@Service
@RequiredArgsConstructor
public class ConfigVersionApplicationService {
    private static final long VALID_MS = 120_000L;
    private static final int HISTORY_WINDOW = 50;
    private static final int MAX_POINTS = 100_000;
    private final ConfigManager manager;
    private final DeviceLifecycleCoordinator lifecycle;
    private final LocalDeviceConfigApplicationService local;
    private final ObjectProvider<SqliteConfigService> storage;
    private final ObjectProvider<WangbinLocalConfigurationPersistence> persistence;
    // 仅供本进程签发短期确认；重启后旧票据自然失效。绝不存储候选或输出无密钥的秘密摘要。
    private final SecretKeySpec signingKey = new SecretKeySpec(new SecureRandom().generateSeed(32), "HmacSHA256");

    private SqliteConfigService store() {
        var service = storage.getIfAvailable();
        if (service == null || !manager.isSqlitePersistenceEnabled()) {
            throw new ConfigApiException(HttpStatus.SERVICE_UNAVAILABLE, "本地配置版本服务不可用", null);
        }
        return service;
    }

    private ConfigManager.DeviceConfigurationSnapshot current(String id) {
        var snapshot = manager.getConfigurationDeviceSnapshot(id);
        if (snapshot.context() == null) return snapshot;
        var device = snapshot.context().getDeviceInfo();
        if (!ConfigManager.CONFIG_SOURCE_LOCAL.equals(device.getConfigSource()) || !Boolean.TRUE.equals(device.getTemporaryConfig())
                || !id.equals(device.getDeviceId()) || snapshot.persistedRevision() <= 0
                || device.getSourceScope() != null && !ConfigManager.LOCAL_SOURCE_SCOPE.equals(device.getSourceScope())) {
            throw new ConfigApiException(HttpStatus.BAD_REQUEST, "仅支持本地持久配置，不能操作远端设备", null);
        }
        return snapshot;
    }

    public History history(String id) {
        var service = store();
        var snapshot = current(id);
        var versions = service.versions(id, Long.MAX_VALUE, HISTORY_WINDOW);
        if (!versions.isEmpty()) {
            var latest = versions.get(0);
            if (snapshot.context() == null ? !"DELETE".equals(latest.operation())
                    : latest.revision() != snapshot.persistedRevision()) throw new ConfigurationConflictException();
        }
        return new History(id, snapshot.persistedRevision(), snapshot.configVersion(), versions);
    }

    private DeviceConfiguration historical(String id, long revision, long base) {
        return store().historicConfiguration(id, revision, base)
                .orElseThrow(() -> new ConfigApiException(HttpStatus.NOT_FOUND, "此实例没有对应的历史证据", null))
                .configuration();
    }

    /** 只读比较无需能够通过今天的协议校验；删除记录的原件是删除前快照，不允许用它重建。 */
    public Impact diff(String id, long base, Long from, long target) {
        var snapshot = current(id);
        requireRevision(id, base, snapshot.persistedRevision());
        DeviceConfiguration left = from != null ? historical(id, from, base)
                : snapshot.context() == null ? null : persistence.getObject().fromRuntime(snapshot.context());
        return new ConfigImpactAnalysis().compare(document(left), document(historical(id, target, base)), List.of(), false);
    }

    public Preview preview(String id, Request request, String actor) {
        if (request.confirmation() != null) throw new IllegalArgumentException();
        return review(id, request, actor, System.currentTimeMillis() + VALID_MS).preview();
    }

    public ApiResult<LocalDeviceConfigResponse> commit(String id, Request request, String actor) {
        Confirmation confirmation = request.confirmation();
        if (confirmation == null || confirmation.ticket() == null || confirmation.ticket().length() != 64
                || confirmation.expiresAt() <= System.currentTimeMillis()) throw expired();
        Review review = review(id, request, actor, confirmation.expiresAt());
        Preview preview = review.preview();
        if (preview.ticket() == null || !MessageDigest.isEqual(preview.ticket().getBytes(StandardCharsets.UTF_8),
                confirmation.ticket().getBytes(StandardCharsets.UTF_8))) throw expired();
        if (preview.confirmationRequired() && !confirmation.risksAccepted()
                || preview.impact().physicalChanges() > 0 && !confirmation.keepIdentity()) {
            throw new ConfigApiException(HttpStatus.BAD_REQUEST, "请先确认变更风险及保留点位身份的语义分界", null);
        }
        try {
            var result = manager.commitReviewedLocalChange(review.change(), () ->
                    System.currentTimeMillis() < confirmation.expiresAt() && lifecycle.getIntentRevision(id) == review.intent());
            return local.savedResult(result, request.startAfterSave(), review.intent());
        } catch (ConfigManager.ReviewExpiredException stale) {
            throw expired();
        }
    }

    private record Review(LocalChange change, Preview preview, long intent) { }

    private Review review(String id, Request request, String actor, long expiresAt) {
        var service = store();
        boolean template = request.kind() == Kind.TEMPLATE_CREATE;
        boolean creating = template || request.kind() == Kind.CREATE;
        if (actor == null || actor.isBlank() || request.kind() == null || request.baseRevision() == null
                || request.baseRevision() < 0 || creating != (request.baseRevision() == 0)
                || template != (request.catalogRevision() != null)
                || template && (request.startAfterSave() || request.replaceAll() || !request.catalogRevision().matches("0|[1-9][0-9]{0,18}"))
                || request.baseVersion() == null || request.baseVersion() < 0) throw new IllegalArgumentException();
        long intent = lifecycle.getIntentRevision(id);
        var current = current(id);
        requireRevision(id, request.baseRevision(), current.persistedRevision());
        boolean restoring = request.kind() == Kind.RESTORE;
        boolean form = request.kind() == Kind.LOCAL || creating;
        if (!form && request.startAfterSave()) throw new IllegalArgumentException();
        DeviceContext draft;
        if (restoring) {
            if (request.targetRevision() == null || request.targetRevision() >= request.baseRevision()
                    || request.device() != null || request.connection() != null || request.points() != null) {
                throw new IllegalArgumentException();
            }
            // 只接受服务端历史引用；禁止从页面原件或已经脱敏的展示掩码恢复凭据。
            var target = historical(id, request.targetRevision(), request.baseRevision());
            if (ConfigImpactAnalysis.hasMask(document(target))) {
                throw new ConfigApiException(HttpStatus.BAD_REQUEST, "该历史包含展示掩码，请通过编辑器重新录入凭据", null);
            }
            draft = persistence.getObject().toRuntime(target);
        } else {
            draft = draft(id, request);
        }
        LocalChange change = manager.reviewLocalChange(id, request.baseRevision(), draft, form);
        if (request.baseVersion() != change.configVersion()) {
            throw new ConfigVersionConflictException(id, request.baseVersion(), change.configVersion());
        }
        var before = document(change.before());
        var after = document(change.candidate());
        if (template) {
            var target = TemplateCreationTarget.from(after);
            if (service.catalog(false, catalog -> catalog.targetOccupied(request.catalogRevision(), target))) {
                throw new ConfigurationConflictException();
            }
            change = change.forTemplate(request.catalogRevision(), target);
        }
        List<String> conflicts = service.conflictingPoints(id, after.points().keySet());
        var impact = new ConfigImpactAnalysis().compare(before, after, conflicts, request.replaceAll());
        String blocked = !conflicts.isEmpty() ? "点位身份已属于其他设备，请分配独立身份"
                : impact.maskedValue() ? "存在无法恢复的掩码，请重新录入"
                : restoring && !change.changed() ? "与当前配置内容相同，无需回退" : null;
        boolean confirm = restoring || impact.removed() > 0 || impact.replaceAll() || impact.cloudChanged()
                || impact.physicalChanges() > 0 || request.startAfterSave();
        String ticket = blocked == null ? sign(id, actor, request, intent, expiresAt, after) : null;
        var preview = new Preview(id, ConfigManager.CONFIG_SOURCE_LOCAL, request.kind(), change.baseRevision(),
                change.configVersion(), request.targetRevision(), impact, change.changed(), confirm, blocked,
                ticket, blocked == null ? expiresAt : null);
        return new Review(change, preview, intent);
    }

    private DeviceContext draft(String id, Request request) {
        var device = request.device();
        if (device == null || !id.equals(device.getDeviceId()) || request.connection() == null
                || request.targetRevision() != null || request.points() == null || request.points().size() > MAX_POINTS
                || device.getConfigSource() != null && !ConfigManager.CONFIG_SOURCE_LOCAL.equals(device.getConfigSource())
                || Boolean.FALSE.equals(device.getTemporaryConfig())
                || device.getSourceScope() != null && !ConfigManager.LOCAL_SOURCE_SCOPE.equals(device.getSourceScope())) {
            throw new IllegalArgumentException();
        }
        Set<String> ids = new HashSet<>();
        for (var point : request.points()) {
            if (point == null || point.getPointId() == null || point.getPointId().isBlank() || !ids.add(point.getPointId())) {
                throw new ConfigApiException(HttpStatus.BAD_REQUEST, "点位身份缺失或重复，不能生成预览", null);
            }
        }
        var context = DeviceContext.of(device, request.connection(), request.points());
        context.getDeviceInfo().setConfigSource(ConfigManager.CONFIG_SOURCE_LOCAL);
        context.getDeviceInfo().setSourceScope(ConfigManager.LOCAL_SOURCE_SCOPE);
        context.getDeviceInfo().setTemporaryConfig(true);
        return context;
    }

    private String sign(String id, String actor, Request request, long intent, long expiresAt, Document candidate) {
        try {
            Mac mac = Mac.getInstance(signingKey.getAlgorithm());
            mac.init(signingKey);
            // 长度前缀避免可变字段拼接歧义；按持久顺序绑定每一个点，忽略服务端生成的时间字段。
            for (Object item : new Object[]{actor, id, ConfigManager.LOCAL_SOURCE_SCOPE, request.kind(),
                    request.baseVersion(), request.baseRevision(), request.targetRevision(), request.startAfterSave(),
                    request.replaceAll(), request.catalogRevision(), intent, expiresAt, candidate.device(), candidate.connection()}) {
                update(mac, String.valueOf(item));
            }
            candidate.points().forEach((pointId, value) -> {
                update(mac, pointId);
                update(mac, value.toString());
            });
            return HexFormat.of().formatHex(mac.doFinal());
        } catch (GeneralSecurityException unavailable) {
            throw new ConfigApiException(HttpStatus.SERVICE_UNAVAILABLE, "暂时无法核对配置确认", null);
        }
    }

    private static void update(Mac mac, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        mac.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        mac.update(bytes);
    }

    private static ConfigApiException expired() {
        return new ConfigApiException(HttpStatus.CONFLICT, "确认过期或目标、配置、主体、启停意图已改变，请保留草稿并重新核对", null);
    }

    private void requireRevision(String id, long expected, long actual) {
        if (expected != actual) throw new ConfigVersionConflictException(id, expected, actual, true);
    }

    /** 保存时间仅作证据索引，不能代替运行切换时间；无证据的区间不得参与跨界聚合。 */
    public Semantics semantics(String id, String pointId) {
        var service = store();
        var current = current(id);
        if (current.context() == null) throw new ConfigApiException(HttpStatus.NOT_FOUND, "本地设备不存在", null);
        var rows = service.pointVersions(id, pointId, current.persistedRevision());
        List<SemanticBoundary> result = new ArrayList<>();
        List<AppliedRevision> applied = new ArrayList<>();
        ObjectNode saved = null, active = null;
        String savedProtocol = null, activeProtocol = null, activeHash = null;
        long boundary = 0;
        for (var row : rows) {
            ObjectNode next = row.pointJson() == null ? null : ConfigImpactAnalysis.entity(row.pointJson());
            if (next != null && !pointId.equals(next.path("pointId").asText())) throw new IllegalStateException();
            // 未切换的中间版本不能成为下一次实际生效的比较基线。
            boolean effective = row.effectiveAt() != null;
            ObjectNode last = effective ? active : saved;
            String protocol = effective ? activeProtocol : savedProtocol;
            List<String> fields = new ArrayList<>();
            if (last == null && next != null) {
                fields.add(!"CREATE".equals(row.operation()) && (effective ? boundary == 0 : row == rows.get(0))
                        ? "firstKnown" : "pointAdded");
            }
            if ((last != null || effective) && next == null) fields.add("pointRemoved");
            if (last != null && next != null) {
                fields.addAll(ConfigImpactAnalysis.physicalFields(last, next, protocol, row.protocol()));
                if (!Objects.equals(protocol, row.protocol())) fields.add("protocolType");
                if (effective && fields.isEmpty() && !Objects.equals(activeHash, row.semanticHash())) {
                    fields.add("physicalFingerprint");
                }
            }
            if (!fields.isEmpty()) {
                result.add(new SemanticBoundary(row.revision(), row.savedAt(), row.effectiveAt(),
                        last == null ? null : last.path("unit").asText(null), next == null ? null : next.path("unit").asText(null),
                        row.effectiveAt() == null ? "UNKNOWN" : "EFFECTIVE", List.copyOf(fields)));
                if (effective) boundary = row.revision();
            }
            if (effective) {
                active = next;
                activeProtocol = row.protocol();
                activeHash = row.semanticHash();
                if (next != null) applied.add(new AppliedRevision(row.revision(), row.savedAt(), row.effectiveAt(),
                        boundary, row.protocol(), row.recordedUnit()));
            }
            saved = next;
            savedProtocol = row.protocol();
        }
        return new Semantics(id, pointId, current.persistedRevision(), rows.isEmpty() ? null : rows.get(0).incarnation(),
                !rows.isEmpty() && "CREATE".equals(rows.get(0).operation()), List.copyOf(result), List.copyOf(applied));
    }
}
