package com.wangbin.collector.core.report.service;

import com.wangbin.collector.common.constant.CommonMapKeys;
import com.wangbin.collector.common.constant.MessageConstant;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.enums.QualityEnum;
import com.wangbin.collector.common.domain.cloud.CloudDeviceIdentity;
import com.wangbin.collector.common.domain.cloud.CloudTargetConfig;
import com.wangbin.collector.core.cloud.service.CloudDeviceIdentityService;
import com.wangbin.collector.core.config.model.ConfigUpdateEvent;
import com.wangbin.collector.core.processor.ProcessResult;
import com.wangbin.collector.core.report.config.ReportProperties;
import com.wangbin.collector.core.report.model.ReportConfig;
import com.wangbin.collector.core.report.model.ReportData;
import com.wangbin.collector.core.report.model.ReportData.AcquisitionSource;
import com.wangbin.collector.core.report.service.support.ReportConfigProvider;
import com.wangbin.collector.core.report.shadow.ShadowManager;
import com.wangbin.collector.core.report.shadow.ShadowManager.EventInfo;
import com.wangbin.collector.core.report.shadow.ShadowManager.ShadowUpdateResult;
import com.wangbin.collector.common.domain.alert.AlertNotification;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** 遥测、事件与告警入口，统一维护本地设备到云端上报身份的运行时映射。 */
@Slf4j
@Service
class CloudReportIngress {
    private static final String DEFAULT_GATEWAY_DEVICE_ID = "gateway";

    private final ReportProperties reportProperties;
    private final ShadowManager shadowManager;
    private final CloudDeviceIdentityService cloudDeviceIdentityService;
    private final ReportConfigProvider reportConfigProvider;
    private final CloudDeliveryCoordinator delivery;
    private final ConcurrentMap<String, String> shadowGatewayMapping = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, CloudDeviceIdentity> shadowIdentities = new ConcurrentHashMap<>();

    CloudReportIngress(ReportProperties reportProperties, ShadowManager shadowManager,
                       CloudDeviceIdentityService cloudDeviceIdentityService,
                       ReportConfigProvider reportConfigProvider, CloudDeliveryCoordinator delivery) {
        this.reportProperties = reportProperties;
        this.shadowManager = shadowManager;
        this.cloudDeviceIdentityService = cloudDeviceIdentityService;
        this.reportConfigProvider = reportConfigProvider;
        this.delivery = delivery;
    }

    void reportPoint(String localDeviceId, DataPoint point, Object cacheValue,
                     java.util.function.Consumer<String> immediateFlush) {
        reportPoint(localDeviceId, point, cacheValue, immediateFlush, null);
    }

    void reportPoint(String localDeviceId, DataPoint point, Object cacheValue,
                     java.util.function.Consumer<String> immediateFlush, AcquisitionSource source) {
        if (localDeviceId == null || point == null || cacheValue == null) {
            return;
        }
        ProcessResult processResult = toProcessResult(cacheValue);
        if (processResult == null) {
            return;
        }
        ShadowUpdateResult updateResult = source == null ? shadowManager.apply(localDeviceId, point, processResult)
                : shadowManager.apply(localDeviceId, point, processResult, source);
        if (!isMqttEnabled()) return;
        afterSample(localDeviceId, point, processResult, immediateFlush, source, updateResult,
                cloudDeviceIdentityService.resolveTarget(localDeviceId), false);
    }

    /** 仅处理尚未进入上报决策的原始采样。按原配置版本冻结云目标，不能用当前别名替代。 */
    boolean resumeSample(String localDeviceId, DataPoint point, Object cacheValue,
                         java.util.function.Consumer<String> immediateFlush, AcquisitionSource source,
                         long version, long sampleAt, java.util.function.BooleanSupplier current) {
        if (!current.getAsBoolean() || !(cacheValue instanceof ProcessResult result)) return false;
        CloudTargetConfig target = cloudDeviceIdentityService.targetForVersion(localDeviceId, version);
        if (target == null || !current.getAsBoolean()) return false;
        var update = shadowManager.applyDelayed(localDeviceId, point, result, source, sampleAt, current);
        if (update.isEmpty() || !current.getAsBoolean()) return false;
        if (isMqttEnabled()) {
            afterSample(localDeviceId, point, result, immediateFlush, source, update.get(), target, true);
        }
        return true;
    }

    private void afterSample(String localDeviceId, DataPoint point, ProcessResult processResult,
                             java.util.function.Consumer<String> immediateFlush, AcquisitionSource source,
                             ShadowUpdateResult updateResult, CloudTargetConfig cloudTarget, boolean delayed) {
        if (cloudTarget == null || !cloudTarget.valid()) {
            if (point.isReportEnabled() || updateResult.eventInfo() != null) {
                delivery.observeDecision(localDeviceId, gatewayDeviceId(), false);
                log.warn("跳过云端上报，设备未配置有效 cloudTarget，设备={}, 点位编码={}",
                        localDeviceId, point.getPointCode());
            }
            return;
        }
        String gatewayDeviceId = gatewayDeviceId();
        rememberCloudContext(localDeviceId, gatewayDeviceId, cloudTarget);
        if (updateResult.changeTriggered()) {
            immediateFlush.accept(localDeviceId);
        }
        EventInfo eventInfo = updateResult.eventInfo();
        if (eventInfo != null) {
            dispatchEvent(gatewayDeviceId, cloudTarget, localDeviceId, point, processResult, eventInfo, source, delayed);
        }
    }

    private ProcessResult toProcessResult(Object cacheValue) {
        if (cacheValue instanceof ProcessResult processResult) {
            return processResult;
        }
        ProcessResult result = new ProcessResult();
        result.setSuccess(true);
        result.setRawValue(cacheValue);
        result.setProcessedValue(cacheValue);
        result.setQuality(QualityEnum.GOOD.getCode());
        return result;
    }

    private String gatewayDeviceId() {
        ReportProperties.Mqtt mqtt = reportProperties.getMqtt();
        if (mqtt == null || mqtt.getGatewayDeviceName() == null || mqtt.getGatewayDeviceName().isBlank()) {
            return DEFAULT_GATEWAY_DEVICE_ID;
        }
        return mqtt.getGatewayDeviceName();
    }
    /**
     * 从正式设备配置恢复影子上报所需的运行时索引。
     *
     * @param localDeviceId 本地设备ID
     * @return 网关设备ID，云身份无效时返回空
     */
    String restoreCloudContext(String localDeviceId) {
        if (localDeviceId == null || localDeviceId.isBlank()) {
            return null;
        }
        CloudTargetConfig cloudTarget = cloudDeviceIdentityService.resolveTarget(localDeviceId);
        if (cloudTarget == null || !cloudTarget.valid()) {
            return null;
        }
        String gatewayDeviceId = gatewayDeviceId();
        rememberCloudContext(localDeviceId, gatewayDeviceId, cloudTarget);
        return gatewayDeviceId;
    }

    CloudDeviceIdentity resolveShadowIdentity(String localDeviceId) {
        CloudDeviceIdentity identity = shadowIdentities.get(localDeviceId);
        if (identity != null && identity.valid()) {
            return identity;
        }
        if (restoreCloudContext(localDeviceId) == null) {
            return null;
        }
        return shadowIdentities.get(localDeviceId);
    }
    private void dispatchEvent(String gatewayDeviceId,
                               CloudTargetConfig cloudTarget,
                               String localDeviceId,
                               DataPoint point,
                               ProcessResult result,
                               EventInfo eventInfo, AcquisitionSource source, boolean delayed) {
        if (cloudTarget == null || !cloudTarget.valid()) {
            return;
        }
        String cloudDeviceName = cloudTarget.getDeviceName();
        // 补偿与正常入口共用事件派发，但不能在补偿中再次按当前设备解析目标。
        ReportConfig reportConfig = delayed ? reportConfigProvider.getConfig(gatewayDeviceId)
                : resolveReportConfig(localDeviceId);
        if (reportConfig == null || !reportConfig.validate()) {
            delivery.observeDecision(localDeviceId, gatewayDeviceId, false);
            log.warn("跳过 event 上报 because 配置 is 无效, 设备={}", cloudDeviceName);
            return;
        }
        ReportData eventData = new ReportData();
        if (source != null) eventData.attachSources(List.of(source));
        eventData.setDeviceId(cloudDeviceName);
        ReportData.applyPointInfo(eventData, point);
        eventData.setTimestamp(System.currentTimeMillis());
        eventData.setMethod(MessageConstant.MESSAGE_TYPE_EVENT_POST);
        eventData.setValue(result.getFinalValue());
        eventData.setQuality(QualityEnum.fromCode(result.getQuality()).getText());
        eventData.addMetadata(CommonMapKeys.RAW_DEVICE_ID, localDeviceId);
        eventData.addMetadata("gatewayDeviceId", gatewayDeviceId);
        eventData.addMetadata("productKey", cloudTarget.getProductKey());
        eventData.addMetadata("cloudDeviceName", cloudTarget.getDeviceName());
        eventData.addMetadata("shadowKey", localDeviceId);
        eventData.addMetadata(CommonMapKeys.EVENT_TYPE, eventInfo.eventType());
        if (eventInfo.level() != null) {
            eventData.addMetadata("eventLevel", eventInfo.level());
        }
        if (eventInfo.message() != null) {
            eventData.addMetadata("eventMessage", eventInfo.message());
        }
        if (eventInfo.ruleId() != null) {
            eventData.addMetadata(CommonMapKeys.RULE_ID, eventInfo.ruleId());
        }
        if (eventInfo.ruleName() != null) {
            eventData.addMetadata(CommonMapKeys.RULE_NAME, eventInfo.ruleName());
        }
        eventData.addMetadata("reportField", point.getReportField());
        if (point.getUnit() != null) {
            eventData.addMetadata(CommonMapKeys.UNIT, point.getUnit());
        }
        if (point.getDeviceName() != null) {
            eventData.addMetadata("deviceName", point.getDeviceName());
        }
        addEventPayload(eventData);
        delivery.dispatchEvent(eventData, reportConfig, gatewayDeviceId);
    }

    void reportAlert(AlertNotification notification) {
        if (!isMqttEnabled() || notification == null) {
            return;
        }
        String localDeviceId = notification.getDeviceId();
        if (localDeviceId == null || localDeviceId.isEmpty()) {
            delivery.preparationUnknown(null, null);
            log.warn("跳过告警上传，原因=设备缺失");
            return;
        }
        try {
            prepareAlert(notification, localDeviceId);
        } catch (RuntimeException failure) {
            delivery.preparationUnknown(localDeviceId, null);
            throw failure;
        }
    }

    private void prepareAlert(AlertNotification notification, String localDeviceId) {
        CloudTargetConfig cloudTarget = cloudDeviceIdentityService.resolveTarget(localDeviceId);
        if (cloudTarget == null || !cloudTarget.valid()) {
            delivery.observeDecision(localDeviceId, gatewayDeviceId(), false);
            log.warn("跳过告警上传，原因=云平台目标缺失，设备={}", localDeviceId);
            return;
        }
        String gatewayDeviceId = gatewayDeviceId();
        rememberCloudContext(localDeviceId, gatewayDeviceId, cloudTarget);
        ReportConfig reportConfig = resolveReportConfig(localDeviceId);
        if (reportConfig == null) {
            delivery.observeDecision(localDeviceId, gatewayDeviceId, false);
            log.warn("跳过告警上传，原因=上报配置缺失，设备={}", localDeviceId);
            return;
        }

        ReportData alertData = new ReportData();
        alertData.setDeviceId(cloudTarget.getDeviceName());
        alertData.setPointId(notification.getPointId());
        String pointCode = Optional.ofNullable(notification.getPointCode())
                .orElse(Optional.ofNullable(notification.getPointId()).orElse("alarm"));
        alertData.setPointCode(pointCode);
        alertData.setPointName(notification.getPointCode());
        alertData.setMethod(MessageConstant.MESSAGE_TYPE_EVENT_POST);
        long timestamp = notification.getTimestamp() > 0
                ? notification.getTimestamp()
                : System.currentTimeMillis();
        alertData.setTimestamp(timestamp);
        alertData.setValue(notification.getValue());
        alertData.setQuality(QualityEnum.WARNING.getText());
        alertData.addMetadata(CommonMapKeys.EVENT_TYPE,
                Optional.ofNullable(notification.getEventType()).orElse("ALARM"));
        alertData.addMetadata("eventLevel",
                Optional.ofNullable(notification.getLevel()).orElse("WARNING"));
        alertData.addMetadata("eventMessage", notification.getMessage());
        if (notification.getRuleId() != null) {
            alertData.addMetadata(CommonMapKeys.RULE_ID, notification.getRuleId());
        }
        if (notification.getRuleName() != null) {
            alertData.addMetadata(CommonMapKeys.RULE_NAME, notification.getRuleName());
        }
        if (notification.getDeviceName() != null) {
            alertData.addMetadata("deviceName", notification.getDeviceName());
        }
        if (notification.getUnit() != null) {
            alertData.addMetadata(CommonMapKeys.UNIT, notification.getUnit());
        }
        alertData.addMetadata(CommonMapKeys.RAW_DEVICE_ID, localDeviceId);
        alertData.addMetadata("gatewayDeviceId", gatewayDeviceId);
        alertData.addMetadata("productKey", cloudTarget.getProductKey());
        alertData.addMetadata("cloudDeviceName", cloudTarget.getDeviceName());
        alertData.addMetadata("shadowKey", localDeviceId);
        alertData.addProperty(pointCode, notification.getValue(),
                timestamp, QualityEnum.WARNING.getText());
        addEventPayload(alertData);
        delivery.dispatchEvent(alertData, reportConfig, gatewayDeviceId);
    }

    private void addEventPayload(ReportData eventData) {
        if (eventData == null) {
            return;
        }
        String identifier = Optional.ofNullable(eventData.getMetadata().get(CommonMapKeys.EVENT_TYPE))
                .map(String::valueOf)
                .filter(value -> !value.isBlank())
                .orElse(eventData.getPointCode() != null ? eventData.getPointCode() : "event");
        Map<String, Object> value = new LinkedHashMap<>();
        value.put(CommonMapKeys.VALUE, eventData.getValue());
        if (eventData.getQuality() != null) {
            value.put(CommonMapKeys.QUALITY, eventData.getQuality());
        }
        if (eventData.getMetadata() != null && !eventData.getMetadata().isEmpty()) {
            value.putAll(eventData.getMetadata());
        }
        eventData.addEvent(identifier, value, eventData.getTimestamp());
    }
    void handleConfigUpdate(ConfigUpdateEvent event) {
        if (event.getDeviceId() != null) {
            evictReportMappings(event.getDeviceId(), "local-delete".equals(event.getConfigType()));
        }
    }

    boolean isMqttEnabled() {
        return reportProperties != null && reportProperties.mqttEnabled();
    }

    private void evictReportMappings(String deviceId, boolean removeShadow) {
        if (deviceId == null) {
            return;
        }
        reportConfigProvider.evict(deviceId);
        String mappedGateway = shadowGatewayMapping.remove(deviceId);
        shadowIdentities.remove(deviceId);
        if (mappedGateway != null) {
            reportConfigProvider.evict(mappedGateway);
        }
        if (removeShadow) {
            shadowManager.removeShadow(deviceId);
        }

        List<String> localDeviceIds = new ArrayList<>();
        shadowGatewayMapping.forEach((localDeviceId, gatewayDeviceId) -> {
            if (deviceId.equals(gatewayDeviceId)) {
                localDeviceIds.add(localDeviceId);
            }
        });
        for (String localDeviceId : localDeviceIds) {
            shadowGatewayMapping.remove(localDeviceId);
            shadowIdentities.remove(localDeviceId);
            if (removeShadow) {
                shadowManager.removeShadow(localDeviceId);
            }
        }
    }

    ReportConfig resolveReportConfig(String deviceId) {
        String gatewayDeviceId = restoreCloudContext(deviceId);
        if (gatewayDeviceId == null) {
            return null;
        }
        ReportConfig config = reportConfigProvider.getConfig(gatewayDeviceId);
        if (config != null && config.validate()) {
            return config;
        }
        return null;
    }

    private void rememberCloudContext(String localDeviceId, String gatewayDeviceId, CloudTargetConfig cloudTarget) {
        shadowGatewayMapping.put(localDeviceId, gatewayDeviceId);
        shadowIdentities.put(localDeviceId, cloudTarget.identity());
    }
}
