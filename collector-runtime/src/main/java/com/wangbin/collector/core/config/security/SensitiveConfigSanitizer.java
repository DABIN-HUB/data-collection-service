package com.wangbin.collector.core.config.security;

import com.wangbin.collector.common.domain.entity.DeviceConnection;
import com.wangbin.collector.common.domain.entity.DeviceInfo;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 配置敏感字段递归脱敏与写入掩码恢复。 */
@Component
public class SensitiveConfigSanitizer {
    public static final String MASKED_VALUE = "******";
    private static final Set<String> SENSITIVE_KEYS = Set.of(
            "password", "devicesecret", "authtoken", "token", "secret",
            "apikey", "accesskey", "accesskeysecret", "privatekey", "clientsecret",
            "authorization", "proxyauthorization", "accesstoken", "refreshtoken", "xapikey",
            "cookie", "setcookie", "passphrase", "keystorepassword", "truststorepassword",
            "snmpauthpassword", "snmpprivpassword", "community", "snmpcommunity", "keypassword", "certificatepassword");

    /** 返回独立投影，不修改缓存里的认证信息。 */
    public DeviceInfo sanitize(DeviceInfo source) {
        if (source == null) return null;
        DeviceInfo target = new DeviceInfo();
        BeanUtils.copyProperties(source, target);
        target.setAuthConfig(sanitizeMap(source.getAuthConfig()));
        return target;
    }

    public DeviceConnection sanitize(DeviceConnection source) {
        if (source == null) return null;
        DeviceConnection target = new DeviceConnection();
        BeanUtils.copyProperties(source, target);
        target.setPassword(mask(source.getPassword()));
        target.setDeviceSecret(mask(source.getDeviceSecret()));
        target.setAuthToken(mask(source.getAuthToken()));
        target.setExtJson(sanitizeMap(source.getExtJson()));
        if (source.getAuthParams() != null) {
            Map<String, String> params = new LinkedHashMap<>();
            source.getAuthParams().forEach((key, value) -> params.put(key, isSensitive(key) ? mask(value) : value));
            target.setAuthParams(params);
        }
        return target;
    }

    /**
     * 将设备和连接作为一个凭据归属单元。先核实目标再恢复，防止只改连接却带走设备层密钥，反之亦然。
     * 局部更新将未提交的一侧原样传入，不得改写缓存对象。扩展可定义替代端点，不能仅比较主机和端口。
     */
    public void restoreForTarget(DeviceInfo device, DeviceConnection connection,
                                 DeviceInfo previousDevice, DeviceConnection previousConnection) {
        boolean keepDevice = device == previousDevice;
        boolean keepConnection = connection == previousConnection;
        boolean inherit = device != null && containsMask(keepDevice
                ? sanitizeMap(device.getAuthConfig()) : device.getAuthConfig());
        if (connection != null) {
            DeviceConnection source = keepConnection ? sanitize(connection) : connection;
            inherit |= MASKED_VALUE.equals(source.getPassword()) || MASKED_VALUE.equals(source.getAuthToken())
                    || MASKED_VALUE.equals(source.getDeviceSecret()) || containsMask(source.getAuthParams())
                    || containsMask(source.getExtJson());
        }
        if (inherit && (!sameDeviceTarget(device, previousDevice) || !sameConnectionTarget(connection, previousConnection))) {
            throw new IllegalArgumentException("设备、通信目标或认证参数已变化，请为新目标重新填写凭据");
        }
        if (!keepDevice) restoreMaskedValues(device, previousDevice);
        if (!keepConnection) restoreMaskedValues(connection, previousConnection);
    }

    private boolean sameDeviceTarget(DeviceInfo next, DeviceInfo old) {
        if (next == null || old == null) return next == old;
        return Objects.equals(next.getDeviceId(), old.getDeviceId())
                && Objects.equals(next.getProtocolType(), old.getProtocolType())
                && Objects.equals(next.getConnectionType(), old.getConnectionType())
                && Objects.equals(next.getIpAddress(), old.getIpAddress())
                && Objects.equals(next.getPort(), old.getPort())
                && Objects.equals(next.getProductKey(), old.getProductKey())
                && Objects.equals(sanitizeMap(next.getAuthConfig()), sanitizeMap(old.getAuthConfig()));
    }

    private boolean sameConnectionTarget(DeviceConnection next, DeviceConnection old) {
        if (next == null || old == null) return next == old;
        return Objects.equals(next.getDeviceId(), old.getDeviceId())
                && Objects.equals(next.getConnectionType(), old.getConnectionType())
                && Objects.equals(next.getConnectionKey(), old.getConnectionKey())
                && Objects.equals(next.getConnectionId(), old.getConnectionId())
                && Objects.equals(next.getHost(), old.getHost()) && Objects.equals(next.getPort(), old.getPort())
                && Objects.equals(next.getUrl(), old.getUrl())
                && Objects.equals(next.getUsername(), old.getUsername())
                && Objects.equals(next.getClientId(), old.getClientId())
                && Objects.equals(next.getProductKey(), old.getProductKey())
                && Objects.equals(next.getSecurityPolicy(), old.getSecurityPolicy())
                && Objects.equals(next.getSslEnabled(), old.getSslEnabled())
                && Objects.equals(next.getSslCertPath(), old.getSslCertPath())
                && Objects.equals(next.getSslKeyPath(), old.getSslKeyPath())
                && Objects.equals(sanitize(next).getAuthParams(), sanitize(old).getAuthParams())
                && Objects.equals(sanitizeMap(next.getExtJson()), sanitizeMap(old.getExtJson()));
    }

    /** 点位扩展没有凭据继承契约。导出按键脱敏，导入时必须显式替换这些掩码。 */
    public Map<String, Object> exportPointOptions(Map<String, Object> options) {
        return sanitizeMap(options);
    }

    /** 点位掩码不能被当作实际参数写回，也不能按数组位置继承其他点位凭据。 */
    public boolean hasMaskedPointOptions(Map<String, Object> options) {
        return containsMask(options);
    }

    private boolean containsMask(Object value) {
        if (value instanceof Map<?, ?> map) {
            return map.entrySet().stream().anyMatch(entry ->
                    (isSensitive(String.valueOf(entry.getKey())) && MASKED_VALUE.equals(entry.getValue()))
                            || containsMask(entry.getValue()));
        }
        return value instanceof List<?> list && list.stream().anyMatch(this::containsMask);
    }

    /** 调用方必须在提交的同一写锁、版本校验之后恢复原值。 */
    public void restoreMaskedValues(DeviceInfo incoming, DeviceInfo existing) {
        if (incoming != null) incoming.setAuthConfig(restoreMap(incoming.getAuthConfig(),
                existing == null ? null : existing.getAuthConfig()));
    }

    public void restoreMaskedValues(DeviceConnection incoming, DeviceConnection existing) {
        if (incoming == null) return;
        incoming.setPassword(restoreSecret(incoming.getPassword(), existing == null ? null : existing.getPassword()));
        incoming.setDeviceSecret(restoreSecret(incoming.getDeviceSecret(), existing == null ? null : existing.getDeviceSecret()));
        incoming.setAuthToken(restoreSecret(incoming.getAuthToken(), existing == null ? null : existing.getAuthToken()));
        incoming.setExtJson(restoreMap(incoming.getExtJson(), existing == null ? null : existing.getExtJson()));
        if (incoming.getAuthParams() != null) {
            Map<String, String> params = new LinkedHashMap<>();
            incoming.getAuthParams().forEach((key, value) -> params.put(key, isSensitive(key)
                    ? restoreSecret(value, existing == null || existing.getAuthParams() == null ? null : existing.getAuthParams().get(key)) : value));
            incoming.setAuthParams(params);
        }
    }

    private String mask(String value) {
        return value == null || value.isBlank() ? null : MASKED_VALUE;
    }

    private String restoreSecret(String value, String existing) {
        if (!MASKED_VALUE.equals(value)) return value;
        if (existing == null || existing.isBlank() || MASKED_VALUE.equals(existing)) throw new IllegalArgumentException("敏感字段掩码没有对应原值");
        return existing;
    }

    private Map<String, Object> sanitizeMap(Map<String, Object> source) {
        if (source == null) return null;
        Map<String, Object> target = new LinkedHashMap<>();
        source.forEach((key, value) -> target.put(key, isSensitive(key)
                ? mask(value == null ? null : String.valueOf(value)) : sanitizeValue(value)));
        return target;
    }

    /** 保持 JSON 对象和数组形状，不扁平化嵌套配置。 */
    private Object sanitizeValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> target = new LinkedHashMap<>();
            map.forEach((key, item) -> target.put(String.valueOf(key), isSensitive(String.valueOf(key))
                    ? mask(item == null ? null : String.valueOf(item)) : sanitizeValue(item)));
            return target;
        }
        if (value instanceof List<?> list) return list.stream().map(this::sanitizeValue).toList();
        return value;
    }

    private Map<String, Object> restoreMap(Map<String, Object> incoming, Map<String, Object> existing) {
        if (incoming == null) return null;
        Map<String, Object> target = new LinkedHashMap<>();
        incoming.forEach((key, value) -> {
            Object previous = existing == null ? null : existing.get(key);
            if (isSensitive(key) && MASKED_VALUE.equals(value)) {
                if (previous == null || MASKED_VALUE.equals(previous)) throw new IllegalArgumentException("敏感字段掩码没有对应原值");
                target.put(key, previous);
            } else target.put(key, restoreValue(value, previous));
        });
        return target;
    }

    private Object restoreValue(Object incoming, Object existing) {
        if (incoming instanceof Map<?, ?> map) {
            Map<String, Object> values = new LinkedHashMap<>();
            map.forEach((key, value) -> values.put(String.valueOf(key), value));
            Map<String, Object> previous = new LinkedHashMap<>();
            if (existing instanceof Map<?, ?> old) old.forEach((key, value) -> previous.put(String.valueOf(key), value));
            return restoreMap(values, previous);
        }
        if (incoming instanceof List<?> list) {
            List<?> previous = existing instanceof List<?> old ? old : List.of();
            List<Object> target = new ArrayList<>();
            for (int index = 0; index < list.size(); index++) {
                target.add(restoreValue(list.get(index), index < previous.size() ? previous.get(index) : null));
            }
            return target;
        }
        return incoming;
    }

    private boolean isSensitive(String key) {
        if (key == null) return false;
        return SENSITIVE_KEYS.contains(key.replace("_", "").replace("-", "").toLowerCase(Locale.ROOT));
    }
}
