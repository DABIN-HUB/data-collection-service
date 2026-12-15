package com.wangbin.collector.api.application;

import com.wangbin.collector.api.controller.dto.ConfigBundle;
import com.wangbin.collector.api.controller.dto.ConfigExportResponse;
import com.wangbin.collector.api.controller.dto.ConfigImportRequest;
import com.wangbin.collector.api.controller.dto.ConfigImportResult;
import com.wangbin.collector.api.exception.ConfigApiException;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.domain.entity.DeviceConnection;
import com.wangbin.collector.common.domain.entity.DeviceInfo;
import com.wangbin.collector.common.web.result.ApiResult;
import com.wangbin.collector.core.collector.CollectionService;
import com.wangbin.collector.core.config.manager.ConfigManager;
import com.wangbin.collector.core.config.model.DeviceContext;
import com.wangbin.collector.core.config.security.SensitiveConfigSanitizer;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.HashMap;

/**
 * 配置导入导出应用服务。
 *
 * <p>承接控制台配置包交换用例，包括导出脱敏、导入配置包补全、敏感占位恢复和批量原子提交。</p>
 */
@Service
@RequiredArgsConstructor
public class ConfigImportExportApplicationService {

    private final ConfigManager configManager;
    private final CollectionService collectionService;
    private final SensitiveConfigSanitizer sensitiveConfigSanitizer;

    /**
     * 导出当前设备配置。
     *
     * @return 配置导出响应
     */
    public ApiResult<ConfigExportResponse> exportConfigs() {
        boolean persisted = configManager.isSqlitePersistenceEnabled();
        List<ConfigBundle> bundles = persisted
                ? configManager.getSqliteConfigurationExportSnapshots().stream()
                        .map(snapshot -> exportBundle(snapshot.context(), snapshot.persistedRevision()))
                        .toList()
                : configManager.getAllDeviceContexts().stream()
                        .map(context -> exportBundle(context, null))
                        .toList();
        ConfigExportResponse response = ConfigExportResponse.builder()
                .transferScope(persisted ? "SQLITE_CONFIGURATION" : "RUNTIME_CONTEXTS")
                .recoveryNotice("仅含设备、连接与点表，保留目标标识；已按已知凭据字段脱敏。点位掩码必须重填，"
                        + "设备与连接掩码仅可在原目标校验通过后沿用。不含项目目录、模板库、历史、待发任务或运行会话，不能替代一致备份。")
                .bundles(bundles)
                .build();
        return success(response);
    }

    private ConfigBundle exportBundle(DeviceContext context, Long persistedRevision) {
        DeviceInfo device = sensitiveConfigSanitizer.sanitize(context.getDeviceInfo());
        if (device != null) device.setLastError(null);
        List<DataPoint> points = context.copyDataPoints();
        for (DataPoint point : points) {
            point.setLastValue(null);
            point.setAdditionalConfig(sensitiveConfigSanitizer.exportPointOptions(point.getAdditionalConfig()));
        }
        return ConfigBundle.builder()
                .device(device)
                .connection(sensitiveConfigSanitizer.sanitize(context.getConnectionConfig()))
                .points(points)
                .persistedRevision(persistedRevision)
                .build();
    }

    /**
     * 导入设备配置。
     *
     * @param request 配置导入请求
     * @return 配置导入结果
     */
    public ApiResult<ConfigImportResult> importConfigs(ConfigImportRequest request) {
        if (request == null || CollectionUtils.isEmpty(request.getBundles())) {
            return error("导入内容不能为空");
        }
        List<DeviceContext> importContexts = new ArrayList<>();
        List<String> deviceIds = new ArrayList<>();
        Map<String, Long> baseRevisions = new HashMap<>();
        for (ConfigBundle bundle : request.getBundles()) {
            ApiResult<ConfigImportResult> invalidResponse = appendImportContext(bundle, importContexts, deviceIds,
                    baseRevisions);
            if (invalidResponse != null) {
                return invalidResponse;
            }
        }

        boolean imported = configManager.replaceDeviceContextsAtomically(importContexts, baseRevisions);
        if (!imported) {
            ConfigImportResult result = ConfigImportResult.builder()
                    .total(request.getBundles().size())
                    .success(0)
                    .failedDevices(deviceIds)
                    .build();
            return error("导入失败，现有配置未发生变化", result);
        }
        // 配置管理器仅为有效差异逐设备发布事件；保留请求字段但不再追加全设备强制重启。

        ConfigImportResult result = ConfigImportResult.builder()
                .total(request.getBundles().size())
                .success(request.getBundles().size())
                .failedDevices(Collections.emptyList())
                .build();
        return success("导入完成", result);
    }

    /**
     * 补充导入配置上下文。
     */
    private ApiResult<ConfigImportResult> appendImportContext(ConfigBundle bundle,
                                                               List<DeviceContext> importContexts,
                                                               List<String> deviceIds, Map<String, Long> baseRevisions) {
        String deviceId = resolveDeviceId(bundle);
        if (!StringUtils.hasText(deviceId)) {
            return error("导入内容存在缺少设备 ID 的配置");
        }
        if (bundle.getConnection() != null && StringUtils.hasText(bundle.getConnection().getDeviceId())
                && !deviceId.equals(bundle.getConnection().getDeviceId())) {
            return error("导入设备与连接身份冲突: " + deviceId);
        }
        ConfigManager.DeviceConfigurationSnapshot snapshot = configManager.getConfigurationDeviceSnapshot(deviceId);
        DeviceContext current = snapshot.context();
        DeviceInfo existing = current == null ? null : current.getDeviceInfo();
        DeviceInfo sourceDevice = bundle.getDevice() != null ? bundle.getDevice() : existing;
        DeviceConnection sourceConnection = bundle.getConnection() != null
                ? bundle.getConnection() : current == null ? null : current.getConnectionConfig();
        List<DataPoint> sourcePoints = bundle.getPoints() == null
                ? current == null ? List.of() : current.getDataPoints() : bundle.getPoints();
        for (DataPoint point : sourcePoints) {
            if (point == null || (StringUtils.hasText(point.getDeviceId()) && !deviceId.equals(point.getDeviceId()))) {
                return error("导入设备与点位身份冲突");
            }
            if (bundle.getPoints() != null && sensitiveConfigSanitizer.hasMaskedPointOptions(point.getAdditionalConfig())) {
                return error("点位扩展含脱敏凭据，请为对应点位重新填写后再导入");
            }
        }
        DeviceContext candidate = DeviceContext.of(sourceDevice, sourceConnection, sourcePoints);
        DeviceInfo device = candidate.getDeviceInfo();
        if (device == null) {
            return error("导入设备不存在且未提供设备基础信息: " + deviceId);
        }
        if (existing != null) {
            if (StringUtils.hasText(device.getConfigSource())
                    && !java.util.Objects.equals(existing.getConfigSource(), device.getConfigSource())) {
                return error("导入不能修改设备配置来源");
            }
            device.setConfigSource(existing.getConfigSource());
            device.setTemporaryConfig(existing.getTemporaryConfig());
        }
        if (configManager.isSqlitePersistenceEnabled()) {
            boolean local = ConfigManager.CONFIG_SOURCE_LOCAL.equalsIgnoreCase(device.getConfigSource())
                    && Boolean.TRUE.equals(device.getTemporaryConfig());
            if (!local || (existing != null && !configManager.isLocalTemporaryDevice(deviceId))) {
                return error("SQLite 模式仅支持明确本地来源的导入，不支持远端或混合导入");
            }
        }
        device.setDeviceId(deviceId);

        DeviceConnection connection = candidate.copyConnectionConfig();
        if (connection != null) {
            connection.setDeviceId(deviceId);
            // 保留掩码直至 Manager 的整批写锁，避免覆盖并发秘密更新。
        }
        List<DataPoint> points = candidate.copyDataPoints();
        importContexts.add(DeviceContext.of(device, connection, points));
        if (bundle.getPersistedRevision() != null) {
            baseRevisions.put(deviceId, bundle.getPersistedRevision());
        }
        deviceIds.add(deviceId);
        return null;
    }

    /**
     * 从配置包中解析设备标识。
     *
     * @param bundle 配置包
     * @return 本地设备唯一标识
     */
    private String resolveDeviceId(ConfigBundle bundle) {
        if (bundle == null) {
            return null;
        }
        if (bundle.getDevice() != null && StringUtils.hasText(bundle.getDevice().getDeviceId())) {
            return bundle.getDevice().getDeviceId();
        }
        if (bundle.getConnection() != null && StringUtils.hasText(bundle.getConnection().getDeviceId())) {
            return bundle.getConnection().getDeviceId();
        }
        return null;
    }

    /**
     * 构建成功响应。
     */
    private <T> ApiResult<T> success(T data) {
        return success("OK", data);
    }

    /**
     * 构建成功响应。
     */
    private <T> ApiResult<T> success(String message, T data) {
        return ApiResult.statusSuccess(message, data);
    }

    /**
     * 抛出参数错误响应。
     */
    private <T> ApiResult<T> error(String message) {
        return error(message, null);
    }

    /**
     * 抛出参数错误响应。
     */
    private <T> ApiResult<T> error(String message, Object data) {
        throw new ConfigApiException(HttpStatus.BAD_REQUEST, message, data);
    }
}
