package com.wangbin.collector.api.application;

import com.wangbin.collector.api.controller.dto.ConfigBundle;
import com.wangbin.collector.api.controller.dto.ConfigDiffResponse;
import com.wangbin.collector.api.controller.dto.ConfigExportResponse;
import com.wangbin.collector.api.controller.dto.ConfigImportRequest;
import com.wangbin.collector.api.controller.dto.ConfigImportResult;
import com.wangbin.collector.api.controller.dto.DevicePointConfigResponse;
import com.wangbin.collector.api.controller.dto.LocalDeviceConfigRequest;
import com.wangbin.collector.api.controller.dto.LocalDeviceConfigResponse;
import com.wangbin.collector.api.exception.ConfigApiException;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.domain.entity.DeviceConnection;
import com.wangbin.collector.common.domain.entity.DeviceInfo;
import com.wangbin.collector.common.web.result.ApiResult;
import com.wangbin.collector.core.collector.CollectionService;
import com.wangbin.collector.core.collector.scheduler.DeviceLifecycleCoordinator;
import com.wangbin.collector.core.collector.runtime.PointRuntimeStateService;
import com.wangbin.collector.core.collector.runtime.PointRuntimeStateSnapshot;
import com.wangbin.collector.core.config.manager.ConfigManager;
import com.wangbin.collector.core.config.manager.ConfigSyncService;
import com.wangbin.collector.core.config.model.DeviceContext;
import com.wangbin.collector.core.config.persistence.WangbinConfigurationPersistenceException;
import com.wangbin.collector.core.config.persistence.WangbinConfigurationPersistenceException.Outcome;
import com.wangbin.collector.core.config.security.SensitiveConfigSanitizer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConfigConsoleApplicationServiceTest {

    private ConfigManager configManager;
    private ConfigSyncService configSyncService;
    private CollectionService collectionService;
    private DeviceLifecycleCoordinator lifecycleCoordinator;
    private PointRuntimeStateService pointRuntimeStateService;
    private ConfigConsoleApplicationService service;

    @BeforeEach
    void setUp() {
        configManager = mock(ConfigManager.class);
        when(configManager.getConfigurationDeviceSnapshot(any()))
                .thenReturn(new ConfigManager.DeviceConfigurationSnapshot(null, 0L, 0L));
        configSyncService = mock(ConfigSyncService.class);
        collectionService = mock(CollectionService.class);
        lifecycleCoordinator = mock(DeviceLifecycleCoordinator.class);
        pointRuntimeStateService = mock(PointRuntimeStateService.class);
        LocalDeviceConfigApplicationService localDeviceConfigApplicationService =
                new LocalDeviceConfigApplicationService(configManager, collectionService, lifecycleCoordinator);
        ConfigImportExportApplicationService configImportExportApplicationService =
                new ConfigImportExportApplicationService(configManager, collectionService, new SensitiveConfigSanitizer());
        service = new ConfigConsoleApplicationService(
                configManager,
                configSyncService,
                new SensitiveConfigSanitizer(),
                pointRuntimeStateService,
                localDeviceConfigApplicationService,
                configImportExportApplicationService,
                new ConfigDiffCalculator());
    }

    @Test
    void deviceListAndDetailUseConfigurationReadsAndPreserveRemoteSource() {
        DeviceInfo local = device("local", "本地设备");
        local.setConfigSource(ConfigManager.CONFIG_SOURCE_LOCAL);
        local.setTemporaryConfig(true);
        DeviceInfo remote = device("remote", "远端设备");
        remote.setConfigSource("remote");
        when(configManager.getConfigurationDeviceList()).thenReturn(
                new com.wangbin.collector.core.config.persistence.WangbinLocalConfigurationPersistence.CurrentList(
                        List.of(local, remote), null));
        when(configManager.getConfigurationDevice("remote")).thenReturn(remote);
        when(configSyncService.getDeviceConfigs()).thenReturn(Map.of("remote", remote));

        var list = service.getAllDevices().getData();
        assertEquals(2, list.getCount());
        assertEquals(List.of("local", "remote"), list.getDevices().stream().map(DeviceInfo::getDeviceId).toList());
        assertEquals("remote", service.getDevice("remote").getData().getLocal().getConfigSource());
        verify(configManager, never()).getAllDevices();
        verify(configManager, never()).getDevice("remote");
        verify(collectionService, never()).startDevice("remote");
    }

    @Test
    void configurationEndpointsUseTargetedReadAndNeverFallbackOnFailure() {
        DeviceInfo device = device("target", "设备");
        device.setConfigSource(ConfigManager.CONFIG_SOURCE_LOCAL);
        device.setTemporaryConfig(true);
        DeviceConnection connection = connection("target", "127.0.0.1");
        connection.setPassword("placeholder-secret");
        DataPoint point = point("target", "temp", "40001");
        var context = DeviceContext.of(device, connection, List.of(point));
        when(configManager.getConfigurationDeviceSnapshot("target"))
                .thenReturn(new ConfigManager.DeviceConfigurationSnapshot(context, 42L, 37L));
        when(configManager.getConfigurationConnection("target")).thenReturn(context);
        when(configManager.getConfigurationPoints("target")).thenReturn(context);

        assertEquals(42L, service.getDeviceBundle("target").getData().getConfigVersion());
        assertEquals(37L, service.getDeviceBundle("target").getData().getPersistedRevision());
        assertEquals(37L, service.getLocalDevice("target").getData().getPersistedRevision());
        assertEquals(SensitiveConfigSanitizer.MASKED_VALUE,
                service.getDeviceBundle("target").getData().getConnection().getPassword());
        assertEquals(SensitiveConfigSanitizer.MASKED_VALUE,
                service.getDeviceConnection("target").getData().getConnection().getPassword());
        assertEquals("40001", service.getDevicePoints("target", false).getData().getPoints().get(0).getAddress());
        assertEquals(42L, service.getLocalDevice("target").getData().getConfigVersion());
        verify(configManager, never()).getConnectionConfig("target");
        verify(configManager, never()).getDataPoints("target");
        verify(collectionService, never()).startDevice("target");

        when(configManager.getConfigurationDeviceSnapshot("target"))
                .thenThrow(new IllegalStateException("database unavailable"));
        assertThrows(IllegalStateException.class, () -> service.getDeviceBundle("target"));
        assertThrows(IllegalStateException.class, () -> service.getLocalDevice("target"));
        when(configManager.getConfigurationPoints("target"))
                .thenThrow(new IllegalStateException("database unavailable"));
        assertThrows(IllegalStateException.class, () -> service.getDevicePoints("target", false));
    }

    @Test
    void missingConfigurationUsesExistingNotFoundResponse() {
        when(configSyncService.getDeviceConfigs()).thenReturn(Map.of());
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ConfigApiException.class,
                () -> service.getDevice("missing")).getHttpStatus());
        when(configManager.getConfigurationDeviceSnapshot("missing"))
                .thenReturn(new ConfigManager.DeviceConfigurationSnapshot(null, 0L));
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ConfigApiException.class,
                () -> service.getDeviceBundle("missing")).getHttpStatus());
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ConfigApiException.class,
                () -> service.getDevicePoints("missing", false)).getHttpStatus());
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ConfigApiException.class,
                () -> service.getDeviceConnection("missing")).getHttpStatus());
    }

    @Test
    void bundleReadsMustUseOneSnapshotRatherThanIndependentGetters() {
        DeviceInfo device = device("coherent", "本地设备");
        device.setConfigSource(ConfigManager.CONFIG_SOURCE_LOCAL);
        device.setTemporaryConfig(true);
        DeviceContext context = DeviceContext.of(device, connection("coherent", "127.0.0.1"),
                List.of(point("coherent", "temp", "40001")));
        when(configManager.getConfigurationDeviceSnapshot("coherent"))
                .thenReturn(new ConfigManager.DeviceConfigurationSnapshot(context, 42L, 37L));

        assertEquals(42L, service.getDeviceBundle("coherent").getData().getConfigVersion());
        LocalDeviceConfigResponse local = service.getLocalDevice("coherent").getData();
        assertEquals(42L, local.getConfigVersion());
        assertEquals("coherent", local.getBundle().getPoints().get(0).getDeviceId());
        verify(configManager, never()).getDevice("coherent");
        verify(configManager, never()).getConnectionConfig("coherent");
        verify(configManager, never()).getDataPoints("coherent");
        verify(configManager, never()).getDeviceConfigVersion("coherent");
    }

    @Test
    void localApplicationConstructorMustResolveThroughSpringWithoutFallback() {
        try (org.springframework.context.annotation.AnnotationConfigApplicationContext context =
                     new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            context.registerBean(ConfigManager.class, () -> configManager);
            context.registerBean(CollectionService.class, () -> collectionService);
            context.registerBean(DeviceLifecycleCoordinator.class, () -> lifecycleCoordinator);
            context.register(LocalDeviceConfigApplicationService.class);
            context.refresh();
            assertTrue(context.getBean(LocalDeviceConfigApplicationService.class) != null);
        }
    }

    @Test
    void localSaveShouldHandOffPendingRestartWithoutIssuingAnotherStart() {
        LocalDeviceConfigRequest request = localRequest("handoff");
        request.setStartAfterSave(true);
        when(lifecycleCoordinator.getIntentRevision("handoff")).thenReturn(7L);
        when(configManager.saveLocalDeviceConfigWithResult(any(), any(), anyList(), eq(false), isNull(), isNull()))
                .thenReturn(new ConfigManager.DeviceConfigCommitResult("handoff", 10L, 11L, 1));
        when(lifecycleCoordinator.startDeviceAfterConfigSave("handoff", 7L))
                .thenReturn(new DeviceLifecycleCoordinator.StartAfterConfigSaveResult(true, "RESTART_PENDING"));

        LocalDeviceConfigResponse response = service.createLocalDevice(request).getData();

        assertEquals(Boolean.TRUE, response.getSaved());
        assertEquals(Boolean.TRUE, response.getChanged());
        assertEquals(Boolean.FALSE, response.getStarted());
        assertEquals("RESTART_PENDING", response.getStartStatus());
        assertEquals(11L, response.getConfigVersion());
        assertEquals(1, response.getPointCount());
        verify(collectionService, never()).startLocalDevice("handoff");
        verify(configManager, never()).getDeviceConfigVersion("handoff");
        verify(configManager, never()).getDataPoints("handoff");
    }

    @Test
    void concurrentStopShouldKeepSuccessfulSaveButSuppressStart() {
        LocalDeviceConfigRequest request = localRequest("stop-save");
        request.setStartAfterSave(true);
        when(lifecycleCoordinator.getIntentRevision("stop-save")).thenReturn(8L);
        when(configManager.saveLocalDeviceConfigWithResult(any(), any(), anyList(), eq(false), isNull(), isNull()))
                .thenReturn(new ConfigManager.DeviceConfigCommitResult("stop-save", 10L, 11L, 1));
        when(lifecycleCoordinator.startDeviceAfterConfigSave("stop-save", 8L))
                .thenReturn(new DeviceLifecycleCoordinator.StartAfterConfigSaveResult(false, "STOP_SUPERSEDED"));

        ApiResult<LocalDeviceConfigResponse> result = service.createLocalDevice(request);

        assertEquals(Boolean.TRUE, result.getData().getSaved());
        assertEquals(Boolean.FALSE, result.getData().getStarted());
        assertEquals("STOP_SUPERSEDED", result.getData().getStartStatus());
        assertTrue(result.getMessage().contains("停止"));
        verify(collectionService, never()).startLocalDevice("stop-save");
    }

    @Test
    void createLocalDeviceShouldSaveAndStartWhenRequested() {
        LocalDeviceConfigRequest request = localRequest("local-create");
        request.setStartAfterSave(true);
        when(configManager.saveLocalDeviceConfigWithResult(
                request.getDevice(),
                request.getConnection(),
                request.getPoints(),
                false, null, null)).thenReturn(new ConfigManager.DeviceConfigCommitResult("local-create", 0L, 1L, 1));
        when(lifecycleCoordinator.startDeviceAfterConfigSave("local-create", 0L))
                .thenReturn(new DeviceLifecycleCoordinator.StartAfterConfigSaveResult(true, "ACCEPTED"));

        ApiResult<LocalDeviceConfigResponse> result = service.createLocalDevice(request);

        assertEquals("success", result.getStatus());
        assertEquals("本地临时设备已保存", result.getMessage());
        assertEquals("local-create", result.getData().getDeviceId());
        assertEquals(ConfigManager.CONFIG_SOURCE_LOCAL, result.getData().getConfigSource());
        assertEquals(Boolean.TRUE, result.getData().getTemporaryConfig());
        assertEquals(Boolean.TRUE, result.getData().getStarted());
        assertEquals(1, result.getData().getPointCount());
        assertEquals(Boolean.TRUE, result.getData().getSaved());
        assertEquals(Boolean.TRUE, result.getData().getChanged());
        assertEquals(1L, result.getData().getConfigVersion());
        verify(configManager).saveLocalDeviceConfigWithResult(
                request.getDevice(), request.getConnection(), request.getPoints(), false, null, null);
        verify(lifecycleCoordinator).startDeviceAfterConfigSave("local-create", 0L);
    }

    @Test
    void createLocalDeviceShouldRejectDuplicateWithoutOverwrite() {
        LocalDeviceConfigRequest request = localRequest("local-dup");
        request.setStartAfterSave(true);
        when(configManager.saveLocalDeviceConfigWithResult(any(DeviceInfo.class), any(DeviceConnection.class), anyList(), eq(false), isNull(), isNull()))
                .thenThrow(new IllegalArgumentException("local temporary device already exists: local-dup"));

        ConfigApiException exception = assertThrows(ConfigApiException.class,
                () -> service.createLocalDevice(request));

        assertEquals(HttpStatus.BAD_REQUEST, exception.getHttpStatus());
        assertEquals("本地配置操作失败，请检查设备、连接和点位配置", exception.getMessage());
        verify(configManager).saveLocalDeviceConfigWithResult(
                request.getDevice(), request.getConnection(), request.getPoints(), false, null, null);
        verify(lifecycleCoordinator, never()).startDeviceAfterConfigSave(eq("local-dup"), anyLong());
        verify(collectionService, never()).startLocalDevice("local-dup");
    }

    @Test
    void createLocalDeviceShouldPassOverwriteFlag() {
        LocalDeviceConfigRequest request = localRequest("local-overwrite");
        request.setOverwrite(true);
        when(configManager.saveLocalDeviceConfigWithResult(
                request.getDevice(),
                request.getConnection(),
                request.getPoints(),
                true, null, null)).thenReturn(new ConfigManager.DeviceConfigCommitResult("local-overwrite", 0L, 1L, 1));

        ApiResult<LocalDeviceConfigResponse> result = service.createLocalDevice(request);

        assertEquals("success", result.getStatus());
        verify(configManager).saveLocalDeviceConfigWithResult(
                request.getDevice(),
                request.getConnection(),
                request.getPoints(),
                true, null, null);
    }

    @Test
    void updateLocalDeviceShouldUseMatchingPathDeviceIdAndOverwrite() {
        LocalDeviceConfigRequest request = localRequest("path-id");
        request.setBaseVersion(73L);
        when(configManager.getConfigurationDevice("path-id")).thenReturn(request.getDevice());
        when(configManager.saveLocalDeviceConfigWithResult(
                request.getDevice(),
                request.getConnection(),
                request.getPoints(),
                true, 73L, null)).thenReturn(new ConfigManager.DeviceConfigCommitResult("path-id", 73L, 74L, 1));

        ApiResult<LocalDeviceConfigResponse> result = service.updateLocalDevice("path-id", request);

        assertEquals("path-id", request.getDevice().getDeviceId());
        assertEquals("path-id", result.getData().getDeviceId());
        assertEquals(74L, result.getData().getConfigVersion());
        verify(configManager).saveLocalDeviceConfigWithResult(
                request.getDevice(),
                request.getConnection(),
                request.getPoints(),
                true, 73L, null);
    }

    @Test
    void updateLocalDeviceShouldRejectConflictingIdentityBeforeSave() {
        LocalDeviceConfigRequest request = localRequest("body-id");
        assertThrows(ConfigApiException.class, () -> service.updateLocalDevice("path-id", request));
        assertEquals("body-id", request.getDevice().getDeviceId());
        verify(configManager, never()).saveLocalDeviceConfigWithResult(any(), any(), anyList(), eq(true), any(), any());
    }

    @Test
    void startFailureAfterSaveShouldRemainSuccessfulSave() {
        LocalDeviceConfigRequest request = localRequest("start-failure");
        request.setStartAfterSave(true);
        when(configManager.saveLocalDeviceConfigWithResult(any(), any(), anyList(), eq(false), isNull(), isNull()))
                .thenReturn(new ConfigManager.DeviceConfigCommitResult("start-failure", 0L, 1L, 1));
        when(lifecycleCoordinator.startDeviceAfterConfigSave("start-failure", 0L)).thenThrow(new IllegalStateException("连接失败"));
        LocalDeviceConfigResponse response = service.createLocalDevice(request).getData();
        assertEquals(Boolean.TRUE, response.getSaved());
        assertEquals(Boolean.TRUE, response.getStartRequested());
        assertEquals(Boolean.FALSE, response.getStarted());
        assertEquals("FAILED", response.getStartStatus());
        assertEquals(1L, response.getConfigVersion());
        assertEquals(1, response.getPointCount());
        assertEquals("启动失败，请检查设备运行状态和服务日志", response.getStartError());
        verify(lifecycleCoordinator).startDeviceAfterConfigSave("start-failure", 0L);
    }

    @Test
    void getLocalDeviceShouldRejectNonLocalDevice() {
        when(configManager.getConfigurationDeviceSnapshot("remote-1"))
                .thenReturn(new ConfigManager.DeviceConfigurationSnapshot(
                        DeviceContext.of(device("remote-1", "远端设备"), null, List.of()), 9L));

        ConfigApiException exception = assertThrows(ConfigApiException.class,
                () -> service.getLocalDevice("remote-1"));

        assertEquals(HttpStatus.BAD_REQUEST, exception.getHttpStatus());
        assertEquals("只能读取本地临时设备配置: remote-1", exception.getMessage());
    }

    @Test
    void deleteRunningLocalDeviceShouldStopBeforeDelete() {
        when(configManager.isLocalTemporaryDevice("local-delete")).thenReturn(true);
        when(collectionService.isDeviceRunning("local-delete")).thenReturn(true);
        when(collectionService.stopDevice("local-delete")).thenReturn(true);
        when(configManager.deleteLocalDeviceConfig("local-delete", null)).thenReturn(true);

        ApiResult<?> result = service.deleteLocalDevice("local-delete");

        assertEquals("success", result.getStatus());
        assertEquals("本地临时设备已删除", result.getMessage());
        verify(collectionService).stopDevice("local-delete");
        verify(configManager).deleteLocalDeviceConfig("local-delete", null);
    }

    @Test
    void deleteRunningLocalDeviceShouldNotDeleteWhenStopFails() {
        when(configManager.isLocalTemporaryDevice("local-running")).thenReturn(true);
        when(collectionService.isDeviceRunning("local-running")).thenReturn(true);
        when(collectionService.stopDevice("local-running")).thenReturn(false);

        ConfigApiException exception = assertThrows(ConfigApiException.class,
                () -> service.deleteLocalDevice("local-running"));

        assertEquals(HttpStatus.BAD_REQUEST, exception.getHttpStatus());
        assertEquals("本地配置操作失败，请检查设备、连接和点位配置", exception.getMessage());
        verify(configManager).isLocalTemporaryDevice("local-running");
        verify(collectionService).isDeviceRunning("local-running");
        verify(collectionService).stopDevice("local-running");
        verify(configManager, never()).deleteLocalDeviceConfig("local-running");
    }

    @Test
    void deleteLocalDeviceShouldRejectNonLocalDevice() {
        when(configManager.isLocalTemporaryDevice("remote-delete")).thenReturn(false);

        ConfigApiException exception = assertThrows(ConfigApiException.class,
                () -> service.deleteLocalDevice("remote-delete"));

        assertEquals(HttpStatus.BAD_REQUEST, exception.getHttpStatus());
        assertEquals("本地配置操作失败，请检查设备、连接和点位配置", exception.getMessage());
        verify(configManager).isLocalTemporaryDevice("remote-delete");
        verify(collectionService, never()).isDeviceRunning("remote-delete");
        verify(collectionService, never()).stopDevice("remote-delete");
        verify(configManager, never()).deleteLocalDeviceConfig("remote-delete");
    }

    @Test
    void diffShouldReportCompletelyInSync() {
        DeviceInfo local = device("sync", "设备");
        DeviceConnection connection = connection("sync", "127.0.0.1");
        DataPoint point = point("sync", "temperature", "40001");
        stubDiffInputs("sync", local, device("sync", "设备"), connection,
                connection("sync", "127.0.0.1"), List.of(point), List.of(point("sync", "temperature", "40001")));

        ConfigDiffResponse diff = service.diff("sync").getData();

        assertFalse(diff.isDeviceChanged());
        assertFalse(diff.isConnectionChanged());
        assertTrue(diff.getMissingPointCodes().isEmpty());
        assertTrue(diff.getExtraPointCodes().isEmpty());
        assertTrue(diff.getChangedPointCodes().isEmpty());
    }

    @Test
    void diffShouldReportDeviceMetadataChanged() {
        stubDiffInputs("dev-change", device("dev-change", "本地"), device("dev-change", "远端"),
                null, null, Collections.emptyList(), Collections.emptyList());

        ConfigDiffResponse diff = service.diff("dev-change").getData();

        assertTrue(diff.isDeviceChanged());
        assertFalse(diff.isConnectionChanged());
    }

    @Test
    void diffShouldReportConnectionChanged() {
        DeviceInfo device = device("conn-change", "设备");
        stubDiffInputs("conn-change", device, device("conn-change", "设备"),
                connection("conn-change", "127.0.0.1"), connection("conn-change", "192.168.1.10"),
                Collections.emptyList(), Collections.emptyList());

        ConfigDiffResponse diff = service.diff("conn-change").getData();

        assertFalse(diff.isDeviceChanged());
        assertTrue(diff.isConnectionChanged());
    }

    @Test
    void diffShouldReportPointAddedOnRemoteAsMissingLocalPoint() {
        DeviceInfo device = device("point-added", "设备");
        stubDiffInputs("point-added", device, device("point-added", "设备"), null, null,
                Collections.emptyList(), List.of(point("point-added", "new-point", "40002")));

        ConfigDiffResponse diff = service.diff("point-added").getData();

        assertEquals(List.of("new-point"), diff.getMissingPointCodes());
        assertTrue(diff.getExtraPointCodes().isEmpty());
        assertTrue(diff.getChangedPointCodes().isEmpty());
    }

    @Test
    void diffShouldReportPointRemovedOnRemoteAsExtraLocalPoint() {
        DeviceInfo device = device("point-removed", "设备");
        stubDiffInputs("point-removed", device, device("point-removed", "设备"), null, null,
                List.of(point("point-removed", "old-point", "40001")), Collections.emptyList());

        ConfigDiffResponse diff = service.diff("point-removed").getData();

        assertTrue(diff.getMissingPointCodes().isEmpty());
        assertEquals(List.of("old-point"), diff.getExtraPointCodes());
        assertTrue(diff.getChangedPointCodes().isEmpty());
    }

    @Test
    void diffShouldReportChangedPointByPointCode() {
        DeviceInfo device = device("point-changed", "设备");
        stubDiffInputs("point-changed", device, device("point-changed", "设备"), null, null,
                List.of(point("point-changed", "temperature", "40001")),
                List.of(point("point-changed", "temperature", "40002")));

        ConfigDiffResponse diff = service.diff("point-changed").getData();

        assertEquals(List.of("temperature"), diff.getChangedPointCodes());
        assertTrue(diff.getMissingPointCodes().isEmpty());
        assertTrue(diff.getExtraPointCodes().isEmpty());
    }

    @Test
    void diffShouldHandleNullAndEmptyPoints() {
        DeviceInfo device = device("empty-points", "设备");
        when(configManager.getDevice("empty-points")).thenReturn(device);
        when(configSyncService.getDeviceConfigs()).thenReturn(Map.of("empty-points", device("empty-points", "设备")));
        when(configManager.getConnectionConfig("empty-points")).thenReturn(null);
        when(configSyncService.getConnectionConfigs()).thenReturn(Collections.emptyMap());
        when(configManager.getDataPoints("empty-points")).thenReturn(null);
        when(configSyncService.getPointConfigs()).thenReturn(Collections.emptyMap());

        ConfigDiffResponse diff = service.diff("empty-points").getData();

        assertTrue(diff.getMissingPointCodes().isEmpty());
        assertTrue(diff.getExtraPointCodes().isEmpty());
        assertTrue(diff.getChangedPointCodes().isEmpty());
    }

    @Test
    void exportConfigsShouldSanitizeConnection() {
        DeviceInfo device = device("export-1", "导出设备");
        DeviceConnection connection = connection("export-1", "127.0.0.1");
        connection.setPassword("placeholder-value");
        when(configManager.getAllDeviceContexts())
                .thenReturn(List.of(DeviceContext.of(device, connection, List.of(point("export-1", "temperature", "40001")))));

        ConfigExportResponse response = service.exportConfigs().getData();

        assertEquals(SensitiveConfigSanitizer.MASKED_VALUE,
                response.getBundles().get(0).getConnection().getPassword());
        assertEquals("placeholder-value", connection.getPassword());
    }

    @Test
    void exportConfigsShouldPreservePointAlarmRules() {
        DeviceInfo device = device("export-alarm", "导出告警设备");
        DeviceConnection connection = connection("export-alarm", "127.0.0.1");
        DataPoint point = point("export-alarm", "temperature", "40001");
        point.setAlarmEnabled(1);
        point.setAlarmRule("[{\"ruleId\":\"r1\",\"operator\":\">\",\"threshold\":10,\"level\":\"WARNING\",\"enabled\":true}]");
        when(configManager.getAllDeviceContexts())
                .thenReturn(List.of(DeviceContext.of(device, connection, List.of(point))));

        ConfigExportResponse response = service.exportConfigs().getData();

        DataPoint exportedPoint = response.getBundles().get(0).getPoints().get(0);
        assertEquals(1, exportedPoint.getAlarmEnabled());
        assertEquals(1, exportedPoint.getAlarmRule().size());
        assertEquals("r1", exportedPoint.getAlarmRule().get(0).getRuleId());
    }

    @Test
    void importConfigsShouldImportValidBundlesAndReloadWhenRequested() {
        ConfigImportRequest request = importRequest(List.of(bundle("import-1")));
        request.setReloadAfterImport(true);
        when(configManager.replaceDeviceContextsAtomically(anyList(), any())).thenReturn(true);

        ApiResult<ConfigImportResult> result = service.importConfigs(request);

        assertEquals("success", result.getStatus());
        assertEquals("导入完成", result.getMessage());
        assertEquals(1, result.getData().getTotal());
        assertEquals(1, result.getData().getSuccess());
        assertTrue(result.getData().getFailedDevices().isEmpty());
        verify(collectionService, never()).reloadAllDevices();
    }

    @Test
    void importConfigsShouldRejectEmptyRequest() {
        ConfigApiException exception = assertThrows(ConfigApiException.class,
                () -> service.importConfigs(new ConfigImportRequest()));

        assertEquals(HttpStatus.BAD_REQUEST, exception.getHttpStatus());
        assertEquals("导入内容不能为空", exception.getMessage());
    }

    @Test
    void importConfigsShouldDeferMaskedConnectionRestorationToManager() {
        DeviceConnection incoming = connection("import-mask", "127.0.0.1");
        incoming.setPassword(SensitiveConfigSanitizer.MASKED_VALUE);
        ConfigBundle bundle = ConfigBundle.builder()
                .device(device("import-mask", "导入设备"))
                .connection(incoming)
                .points(List.of(point("import-mask", "temperature", "40001")))
                .build();

        when(configManager.replaceDeviceContextsAtomically(anyList(), any())).thenReturn(true);
        ArgumentCaptor<List<DeviceContext>> captor = ArgumentCaptor.forClass(List.class);

        ApiResult<ConfigImportResult> result = service.importConfigs(importRequest(List.of(bundle)));

        verify(configManager).replaceDeviceContextsAtomically(captor.capture(), any());
        assertEquals("success", result.getStatus());
        assertEquals(1, result.getData().getSuccess());
        assertEquals(SensitiveConfigSanitizer.MASKED_VALUE,
                captor.getValue().get(0).getConnectionConfig().getPassword());
        assertEquals(SensitiveConfigSanitizer.MASKED_VALUE, incoming.getPassword());
        assertFalse(incoming == captor.getValue().get(0).getConnectionConfig());
        assertEquals("import-mask", captor.getValue().get(0).getDeviceId());
        assertEquals("temperature", captor.getValue().get(0).getDataPoints().get(0).getPointCode());
        verify(configManager, never()).getConnectionConfig("import-mask");
        verify(collectionService, never()).reloadAllDevices();
    }

    @Test
    void importConfigsShouldRejectInvalidBundle() {
        ConfigApiException exception = assertThrows(ConfigApiException.class,
                () -> service.importConfigs(importRequest(List.of(ConfigBundle.builder().build()))));

        assertEquals(HttpStatus.BAD_REQUEST, exception.getHttpStatus());
        assertEquals("导入内容存在缺少设备 ID 的配置", exception.getMessage());
        verify(configManager, never()).replaceDeviceContextsAtomically(anyList(), any());
    }

    @Test
    void importConfigsShouldReportAtomicFailureCounts() {
        ConfigImportRequest request = importRequest(List.of(bundle("fail-1"), bundle("fail-2")));
        when(configManager.replaceDeviceContextsAtomically(anyList(), any())).thenReturn(false);

        ConfigApiException exception = assertThrows(ConfigApiException.class,
                () -> service.importConfigs(request));

        assertEquals(HttpStatus.BAD_REQUEST, exception.getHttpStatus());
        assertEquals("导入失败，现有配置未发生变化", exception.getMessage());
        ConfigImportResult result = (ConfigImportResult) exception.getData();
        assertEquals(2, result.getTotal());
        assertEquals(0, result.getSuccess());
        assertEquals(List.of("fail-1", "fail-2"), result.getFailedDevices());
        verify(collectionService, never()).reloadAllDevices();
    }

    @Test
    void importConfigsShouldReportDuplicateDeviceIdsAsAtomicFailureWithoutPartialSuccess() {
        ConfigImportRequest request = importRequest(List.of(bundle("dup-import"), bundle("dup-import")));
        when(configManager.replaceDeviceContextsAtomically(anyList(), any())).thenReturn(false);

        ConfigApiException exception = assertThrows(ConfigApiException.class,
                () -> service.importConfigs(request));

        ConfigImportResult result = (ConfigImportResult) exception.getData();
        assertEquals(2, result.getTotal());
        assertEquals(0, result.getSuccess());
        assertEquals(List.of("dup-import", "dup-import"), result.getFailedDevices());
    }

    @Test
    void getDevicePointsWithAdaptiveShouldNotMutateOriginalPoint() {
        DataPoint original = point("adaptive-1", "temperature", "40001");
        when(configManager.getConfigurationPoints("adaptive-1"))
                .thenReturn(DeviceContext.of(device("adaptive-1", "设备"), null, List.of(original)));
        when(pointRuntimeStateService.snapshot("adaptive-1", original))
                .thenReturn(new PointRuntimeStateSnapshot(5000L, 3, "42", 0.25D, 12345L));

        DevicePointConfigResponse response = service.getDevicePoints("adaptive-1", true).getData();
        DataPoint projected = response.getPoints().get(0);

        assertEquals(5000L, projected.getCurrentCollectionInterval());
        assertEquals(3, projected.getStableCount());
        assertEquals("42", projected.getLastValue());
        assertEquals(0.25D, projected.getChangeRate());
        assertEquals(12345L, projected.getLastAdjustTime());
        assertEquals(0L, original.getCurrentCollectionInterval());
        assertEquals(0, original.getStableCount());
        assertNull(original.getLastValue());
        assertEquals(0D, original.getChangeRate());
        assertEquals(0L, original.getLastAdjustTime());
        assertFalse(projected == original);
    }

    @Test
    void getDevicePointsWithAdaptiveShouldPreserveAlarmRule() {
        DataPoint original = point("adaptive-alarm", "temperature", "40001");
        original.setAlarmEnabled(1);
        original.setAlarmRule("[{\"ruleId\":\"r1\",\"operator\":\">\",\"threshold\":10,\"level\":\"WARNING\",\"enabled\":true}]");
        when(configManager.getConfigurationPoints("adaptive-alarm"))
                .thenReturn(DeviceContext.of(device("adaptive-alarm", "设备"), null, List.of(original)));
        when(pointRuntimeStateService.snapshot("adaptive-alarm", original))
                .thenReturn(new PointRuntimeStateSnapshot(5000L, 3, "42", 0.25D, 12345L));

        DevicePointConfigResponse response = service.getDevicePoints("adaptive-alarm", true).getData();

        DataPoint projected = response.getPoints().get(0);
        assertEquals(1, projected.getAlarmRule().size());
        assertEquals("r1", projected.getAlarmRule().get(0).getRuleId());
    }

    @Test
    void bundleCommitReturnsSqliteRevisionAndPassesSubmittedRevisionToManager() {
        DeviceInfo local = device("bundle-revision", "before");
        local.setConfigSource(ConfigManager.CONFIG_SOURCE_LOCAL);
        local.setTemporaryConfig(true);
        DeviceConnection link = connection("bundle-revision", "127.0.0.1");
        DataPoint dataPoint = point("bundle-revision", "temperature", "40001");
        var request = new com.wangbin.collector.api.controller.dto.DeviceConfigBundleRequest(
                40L, 12L, local, link, List.of(dataPoint));
        when(configManager.replaceDeviceContextAtomically("bundle-revision", local, link,
                request.getPoints(), 40L, 12L))
                .thenReturn(new ConfigManager.DeviceConfigCommitResult("bundle-revision", 40L, 41L, 1, 13L));

        var response = service.commitDeviceBundle("bundle-revision", request).getData();

        assertEquals("bundle-revision", response.getDeviceId());
        assertEquals(41L, response.getConfigVersion());
        assertEquals(13L, response.getPersistedRevision());
        verify(configManager).replaceDeviceContextAtomically("bundle-revision", local, link,
                request.getPoints(), 40L, 12L);
    }

    @Test
    void localCreateReturnsCommittedRevisionSeparatelyFromJvmVersion() {
        var request = localRequest("local-revision");
        request.setBaseRevision(0L);
        when(configManager.saveLocalDeviceConfigWithResult(request.getDevice(), request.getConnection(),
                request.getPoints(), false, null, 0L))
                .thenReturn(new ConfigManager.DeviceConfigCommitResult("local-revision", 0L, 101L, 1, 1L));

        var response = service.createLocalDevice(request).getData();

        assertEquals(Boolean.TRUE, response.getSaved());
        assertEquals(101L, response.getConfigVersion());
        assertEquals(1L, response.getPersistedRevision());
    }

    @Test
    void importPassesSubmittedRevisionsAsOneBatch() {
        var first = bundle("import-a");
        first.getDevice().setConfigSource(ConfigManager.CONFIG_SOURCE_LOCAL);
        first.getDevice().setTemporaryConfig(true);
        first.setPersistedRevision(7L);
        var second = bundle("import-b");
        second.getDevice().setConfigSource(ConfigManager.CONFIG_SOURCE_LOCAL);
        second.getDevice().setTemporaryConfig(true);
        second.setPersistedRevision(9L);
        when(configManager.isSqlitePersistenceEnabled()).thenReturn(true);
        when(configManager.replaceDeviceContextsAtomically(anyList(), eq(Map.of("import-a", 7L, "import-b", 9L))))
                .thenReturn(true);

        var result = service.importConfigs(importRequest(List.of(first, second))).getData();

        assertEquals(2, result.getTotal());
        assertEquals(2, result.getSuccess());
        verify(configManager).replaceDeviceContextsAtomically(anyList(), eq(Map.of("import-a", 7L, "import-b", 9L)));
    }

    @Test
    void localSaveShouldPropagateCommittedFailureWithoutStartingOrPretendingRollback() {
        for (Outcome outcome : List.of(Outcome.COMMITTED_RECONCILED,
                Outcome.COMMITTED_RECOVERY_REQUIRED, Outcome.COMMITTED_APPLY_FAILED)) {
            String deviceId = "save-" + outcome.name();
            LocalDeviceConfigRequest request = localRequest(deviceId);
            request.setStartAfterSave(true);
            request.setBaseVersion(91L);
            WangbinConfigurationPersistenceException failure =
                    new WangbinConfigurationPersistenceException(outcome, List.of(deviceId));
            when(configManager.saveLocalDeviceConfigWithResult(
                    request.getDevice(), request.getConnection(), request.getPoints(), false, 91L, null))
                    .thenThrow(failure);

            WangbinConfigurationPersistenceException actual = assertThrows(
                    WangbinConfigurationPersistenceException.class, () -> service.createLocalDevice(request));

            assertSame(failure, actual);
            assertEquals(outcome, actual.getOutcome());
            assertTrue(actual.isCommitted());
            assertEquals(outcome == Outcome.COMMITTED_RECONCILED, actual.isReconciled());
            assertEquals(List.of(deviceId), actual.getDeviceIds());
            verify(configManager).saveLocalDeviceConfigWithResult(
                    request.getDevice(), request.getConnection(), request.getPoints(), false, 91L, null);
            verify(lifecycleCoordinator, never()).startDeviceAfterConfigSave(eq(deviceId), anyLong());
            verify(collectionService, never()).startLocalDevice(deviceId);
            verify(collectionService, never()).getDeviceRuntimeSnapshot(deviceId);
        }
    }

    @Test
    void localDeleteShouldPropagateCommittedFailureWithoutPretendingRollback() {
        for (Outcome outcome : List.of(Outcome.COMMITTED_RECONCILED,
                Outcome.COMMITTED_RECOVERY_REQUIRED, Outcome.COMMITTED_APPLY_FAILED)) {
            String deviceId = "delete-" + outcome.name();
            when(configManager.isLocalTemporaryDevice(deviceId)).thenReturn(true);
            when(collectionService.isDeviceRunning(deviceId)).thenReturn(true);
            when(collectionService.stopDevice(deviceId)).thenReturn(true);
            WangbinConfigurationPersistenceException failure =
                    new WangbinConfigurationPersistenceException(outcome, List.of(deviceId));
            when(configManager.deleteLocalDeviceConfig(deviceId, null)).thenThrow(failure);

            WangbinConfigurationPersistenceException actual = assertThrows(
                    WangbinConfigurationPersistenceException.class, () -> service.deleteLocalDevice(deviceId));

            assertSame(failure, actual);
            assertEquals(outcome, actual.getOutcome());
            assertTrue(actual.isCommitted());
            assertEquals(outcome == Outcome.COMMITTED_RECONCILED, actual.isReconciled());
            assertEquals(List.of(deviceId), actual.getDeviceIds());
            verify(collectionService).stopDevice(deviceId);
            verify(configManager).deleteLocalDeviceConfig(deviceId, null);
            verify(collectionService, never()).startLocalDevice(deviceId);
            verify(lifecycleCoordinator, never()).startDeviceAfterConfigSave(eq(deviceId), anyLong());
        }
    }

    @Test
    void importShouldPropagateCommittedBatchFailureWithoutReportingUnchangedConfiguration() {
        for (Outcome outcome : List.of(Outcome.COMMITTED_RECONCILED,
                Outcome.COMMITTED_RECOVERY_REQUIRED, Outcome.COMMITTED_APPLY_FAILED)) {
            String firstId = "import-first-" + outcome.name();
            String secondId = "import-second-" + outcome.name();
            ConfigImportRequest request = importRequest(List.of(bundle(firstId), bundle(secondId)));
            request.setReloadAfterImport(true);
            WangbinConfigurationPersistenceException failure =
                    new WangbinConfigurationPersistenceException(outcome, List.of(firstId, secondId));
            doThrow(failure).when(configManager).replaceDeviceContextsAtomically(anyList(), any());

            WangbinConfigurationPersistenceException actual = assertThrows(
                    WangbinConfigurationPersistenceException.class, () -> service.importConfigs(request));

            assertSame(failure, actual);
            assertEquals(outcome, actual.getOutcome());
            assertTrue(actual.isCommitted());
            assertEquals(outcome == Outcome.COMMITTED_RECONCILED, actual.isReconciled());
            assertEquals(List.of(firstId, secondId), actual.getDeviceIds());
        }
        ArgumentCaptor<List<DeviceContext>> captor = ArgumentCaptor.forClass(List.class);
        verify(configManager, times(3)).replaceDeviceContextsAtomically(captor.capture(), any());
        for (List<DeviceContext> submitted : captor.getAllValues()) {
            assertEquals(2, submitted.size());
        }
        verify(collectionService, never()).reloadAllDevices();
    }

    private void stubDiffInputs(String deviceId,
                                DeviceInfo localDevice,
                                DeviceInfo remoteDevice,
                                DeviceConnection localConnection,
                                DeviceConnection remoteConnection,
                                List<DataPoint> localPoints,
                                List<DataPoint> remotePoints) {
        when(configManager.getDevice(deviceId)).thenReturn(localDevice);
        when(configSyncService.getDeviceConfigs()).thenReturn(remoteDevice == null
                ? Collections.emptyMap() : Map.of(deviceId, remoteDevice));
        when(configManager.getConnectionConfig(deviceId)).thenReturn(localConnection);
        when(configSyncService.getConnectionConfigs()).thenReturn(remoteConnection == null
                ? Collections.emptyMap() : Map.of(deviceId, remoteConnection));
        when(configManager.getDataPoints(deviceId)).thenReturn(localPoints);
        when(configSyncService.getPointConfigs()).thenReturn(remotePoints == null
                ? Collections.emptyMap() : Map.of(deviceId, remotePoints));
    }

    private ConfigImportRequest importRequest(List<ConfigBundle> bundles) {
        ConfigImportRequest request = new ConfigImportRequest();
        request.setBundles(bundles);
        return request;
    }

    private ConfigBundle bundle(String deviceId) {
        return ConfigBundle.builder()
                .device(device(deviceId, "导入设备"))
                .connection(connection(deviceId, "127.0.0.1"))
                .points(List.of(point(deviceId, "temperature", "40001")))
                .build();
    }

    private LocalDeviceConfigRequest localRequest(String deviceId) {
        LocalDeviceConfigRequest request = LocalDeviceConfigRequest.builder()
                .device(device(deviceId, "本地设备"))
                .connection(connection(deviceId, "127.0.0.1"))
                .points(List.of(point(deviceId, "temperature", "40001")))
                .build();
        when(configManager.getDataPoints(deviceId)).thenReturn(request.getPoints());
        return request;
    }

    private DeviceInfo device(String deviceId, String deviceName) {
        DeviceInfo device = new DeviceInfo();
        device.setDeviceId(deviceId);
        device.setDeviceName(deviceName);
        device.setProtocolType("MODBUS_TCP");
        device.setCollectionInterval(2000);
        return device;
    }

    private DeviceConnection connection(String deviceId, String host) {
        DeviceConnection connection = new DeviceConnection();
        connection.setDeviceId(deviceId);
        connection.setConnectionType("MODBUS_TCP");
        connection.setHost(host);
        connection.setPort(502);
        return connection;
    }

    private DataPoint point(String deviceId, String pointCode, String address) {
        DataPoint point = new DataPoint();
        point.setDeviceId(deviceId);
        point.setPointCode(pointCode);
        point.setPointName(pointCode);
        point.setAddress(address);
        point.setDataType("FLOAT");
        return point;
    }
}
