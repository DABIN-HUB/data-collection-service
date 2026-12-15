package com.wangbin.collector.api.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.wangbin.collector.api.application.ConfigImpactAnalysis.Document;
import com.wangbin.collector.common.constant.CommonMapKeys;
import com.wangbin.collector.core.config.persistence.ProjectCatalog.Target;

import java.util.List;

/** 仅从服务端归一后的候选配置提取占用条件，不信任页面另交的预检目标。 */
final class TemplateCreationTarget {
    private static final List<String> STATIONS = List.of("slaveId", "unitId", "stationId", "stationNo",
            "commonAddress", "meterAddress", "remoteDeviceInstance", "plcNode", "slot", "linkAddress", "targetAmsNetId");
    private static final List<String> ENDPOINTS = List.of("endpointUrl", "endpoint", "brokerUrl",
            "plc4xConnectionString", "bridgeBaseUrl");

    private TemplateCreationTarget() { }

    static Target from(Document document) {
        var device = document.device();
        var connection = document.connection();
        var extra = connection.path("extJson");
        var cloud = device.path("cloudTarget");
        String host = first(connection.path(CommonMapKeys.HOST), extra.path("endpointHost"), device.path("ipAddress"));
        String port = first(connection.path(CommonMapKeys.PORT), extra.path("endpointPort"), device.path(CommonMapKeys.PORT));
        String url = first(connection.path("url"));
        for (String name : ENDPOINTS) {
            String value = first(extra.path(name));
            if (value.isEmpty()) continue;
            if (!url.isEmpty() && !url.equals(value)) throw invalid();
            url = value;
        }
        String station = "";
        for (String name : STATIONS) {
            station = first(extra.path(name));
            if (!station.isEmpty()) break;
        }
        Integer number = null;
        if (!port.isEmpty()) {
            if (!port.matches("[0-9]{1,5}")) throw invalid();
            number = Integer.valueOf(port);
        }
        Target target = new Target(first(device.path(CommonMapKeys.DEVICE_ID)), first(device.path(CommonMapKeys.DEVICE_NAME)),
                first(device.path("protocolType"), device.path("connectionType")), host, number, url,
                first(extra.path("serialPort")), station, first(cloud.path("productKey")), first(cloud.path(CommonMapKeys.DEVICE_NAME)));
        ProjectCatalogApplicationService.validateTarget(target);
        return target;
    }

    private static String first(JsonNode... fields) {
        for (JsonNode field : fields) {
            if (field.isMissingNode() || field.isNull()) continue;
            if (!field.isTextual() && !field.isIntegralNumber()) throw invalid();
            if (!field.asText().isEmpty()) return field.asText();
        }
        return "";
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("实例目标不明确，请核对连接参数");
    }
}
