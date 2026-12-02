package com.wangbin.collector.core.config.loader;

import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.domain.entity.DeviceConnection;
import com.wangbin.collector.common.domain.entity.DeviceInfo;
import com.wangbin.collector.common.web.result.ApiResult;
import com.wangbin.collector.core.config.CollectorProperties;
import com.wangbin.collector.core.config.model.ConfigLoadResult;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.HttpClientErrorException;

import java.time.Duration;
import java.util.Collections;
import java.util.List;

/**
 * 通过远程配置接口加载设备、点位和连接配置。
 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "collector.config", name = "loader", havingValue = "remote", matchIfMissing = true)
public class RemoteConfigLoader implements ConfigLoader {

    private static final String API_TOKEN_HEADER = "X-API-Token";
    private static final String TENANT_ID_HEADER = "tenant-id";

    private final CollectorProperties.ConfigConfig configProperties;
    private final RestTemplate restTemplate;
    private final RemoteConfigSnapshotDecoder snapshotDecoder = new RemoteConfigSnapshotDecoder();

    /**
     * 创建远程配置加载器并设置接口调用超时。
     */
    public RemoteConfigLoader(RestTemplateBuilder restTemplateBuilder,
                              CollectorProperties collectorProperties) {
        this.configProperties = collectorProperties.getConfig();
        this.restTemplate = restTemplateBuilder
                .setConnectTimeout(Duration.ofSeconds(5))
                .setReadTimeout(Duration.ofSeconds(10))
                .build();
    }

    /**
     * 加载同一事务生成的远端版本化全量快照；旧的设备、连接、点位分请求仅保留兼容 API。
     */
    @Override
    public ConfigLoadResult loadSnapshotResult() {
        String url = configProperties.getYunUrl() + "/iot/collector/config/snapshot/"
                + configProperties.getServiceId();
        try {
            ResponseEntity<ApiResult<JsonNode>> response = restTemplate.exchange(
                    url, HttpMethod.GET, createAuthRequest(), new ParameterizedTypeReference<>() {
                    });
            JsonNode data = readSuccessfulData(response, "配置全量快照");
            RemoteConfigSnapshotDecoder.DecodedSnapshot decoded = snapshotDecoder.decode(
                    data, configProperties.getServiceId());
            return ConfigLoadResult.success(decoded.snapshot(), decoded.sourceVersion(), decoded.snapshotVersion());
        } catch (ResourceAccessException exception) {
            return ConfigLoadResult.failed("远端配置服务不可达");
        } catch (Exception exception) {
            String message = exception instanceof ConfigLoadException configLoadException
                    ? configLoadException.getMessage() : "加载远端配置全量快照失败";
            return ConfigLoadResult.rejected(message);
        }
    }

    /**
     * 加载全部远程设备配置。
     */
    @Override
    public List<DeviceInfo> loadAllDevices() {
        String url = configProperties.getYunUrl() + "/iot/collector/config/devices?serviceId=" + configProperties.getServiceId();
        try {
            ResponseEntity<ApiResult<List<DeviceInfo>>> response = restTemplate.exchange(
                    url, HttpMethod.GET, createAuthRequest(), new ParameterizedTypeReference<>() {
                    });
            return readRequiredList(response, "设备列表");
        } catch (Exception exception) {
            if (exception instanceof ConfigLoadException configLoadException) {
                throw configLoadException;
            }
            throw new ConfigLoadException("加载远程设备配置失败，继续保留最后有效配置", exception);
        }
    }

    /**
     * 加载单个远程设备配置。
     */
    @Override
    public DeviceInfo loadDevice(String deviceId) {
        try {
            String url = configProperties.getYunUrl() + "/iot/collector/config/device/" + deviceId;
            ResponseEntity<ApiResult<DeviceInfo>> response = restTemplate.exchange(
                    url, HttpMethod.GET, createAuthRequest(), new ParameterizedTypeReference<>() {
                    });
            return readSuccessfulData(response, "设备=" + deviceId);
        } catch (HttpClientErrorException.NotFound exception) {
            return null;
        } catch (Exception exception) {
            if (exception instanceof ConfigLoadException configLoadException) {
                throw configLoadException;
            }
            throw new ConfigLoadException("加载远程设备配置失败，设备=" + deviceId, exception);
        }
    }

    /**
     * 加载远程点位配置。
     */
    @Override
    public List<DataPoint> loadDataPoints(String deviceId) {
        try {
            String url = configProperties.getYunUrl() + "/iot/collector/config/points/" + deviceId;
            ResponseEntity<ApiResult<List<DataPoint>>> response = restTemplate.exchange(
                    url, HttpMethod.GET, createAuthRequest(), new ParameterizedTypeReference<>() {
                    });
            return readRequiredList(response, "点位列表，设备=" + deviceId);
        } catch (Exception exception) {
            if (exception instanceof ConfigLoadException configLoadException) {
                throw configLoadException;
            }
            throw new ConfigLoadException("加载远程点位配置失败，设备=" + deviceId, exception);
        }
    }

    /**
     * 加载远程连接配置。
     */
    @Override
    public DeviceConnection loadConnectionConfig(String deviceId) {
        try {
            String url = configProperties.getYunUrl() + "/iot/collector/config/connection/" + deviceId;
            ResponseEntity<ApiResult<DeviceConnection>> response = restTemplate.exchange(
                    url, HttpMethod.GET, createAuthRequest(), new ParameterizedTypeReference<>() {
                    });
            return readSuccessfulData(response, "连接，设备=" + deviceId);
        } catch (Exception exception) {
            if (exception instanceof ConfigLoadException configLoadException) {
                throw configLoadException;
            }
            throw new ConfigLoadException("加载远程连接配置失败，设备=" + deviceId, exception);
        }
    }

    /** 只有显式数组才能表示列表结果；缺失数据不能当作空清单应用。 */
    private static <T> List<T> readRequiredList(ResponseEntity<ApiResult<List<T>>> response, String resource) {
        List<T> data = readSuccessfulData(response, resource);
        if (data == null) {
            throw new ConfigLoadException("远程配置响应缺少列表数据：" + resource);
        }
        return data;
    }

    /** HTTP 成功不表示业务成功，不把上游响应内容写入异常。 */
    private static <T> T readSuccessfulData(ResponseEntity<ApiResult<T>> response, String resource) {
        ApiResult<T> body = response.getBody();
        if (response.getStatusCode() != HttpStatus.OK || body == null) {
            throw new ConfigLoadException("远程配置响应异常：" + resource + "，HTTP 状态=" + response.getStatusCode());
        }
        if (!body.isSuccess()) {
            throw new ConfigLoadException("远程配置接口返回业务失败：" + resource);
        }
        return body.getData();
    }

    /**
     * 创建远程配置接口鉴权请求头。
     */
    private HttpEntity<String> createAuthRequest() {
        HttpHeaders headers = new HttpHeaders();
        headers.set(API_TOKEN_HEADER, getApiToken());
        headers.set(TENANT_ID_HEADER, configProperties.getTenantId());
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(Collections.singletonList(MediaType.APPLICATION_JSON));
        return new HttpEntity<>(headers);
    }

    private String getApiToken() {
        if (configProperties.getApiToken() != null && !configProperties.getApiToken().trim().isEmpty()) {
            return configProperties.getApiToken().trim();
        }
        String envToken = System.getenv("COLLECTOR_API_TOKEN");
        if (envToken != null && !envToken.trim().isEmpty()) {
            return envToken.trim();
        }
        log.warn("远程配置接口令牌未配置，将使用空令牌");
        return "";
    }
}
