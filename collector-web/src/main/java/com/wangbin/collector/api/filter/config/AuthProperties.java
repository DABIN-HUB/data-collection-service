package com.wangbin.collector.api.filter.config;

import lombok.Data;
import lombok.ToString;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 鉴权配置.
 */
@Data
@ConfigurationProperties(prefix = "collector.auth")
public class AuthProperties {

    private boolean enabled = true;
    private List<String> permitAllPaths = new ArrayList<>(List.of(
            "/health", "/actuator/health", "/actuator/health/**", "/desktop/**"));
    private List<String> ipAllowList = new ArrayList<>();
    private List<String> trustedProxyRanges = new ArrayList<>();
    private boolean allowIpAuthentication;

    private String tokenHeader = "X-Collector-Token";
    private String serviceHeader = "X-Collector-Service";
    private String signatureHeader = "X-Collector-Signature";
    private String timestampHeader = "X-Collector-Timestamp";
    private String keyVersionHeader = "X-Collector-Key-Version";
    private String nonceHeader = "X-Collector-Nonce";
    private int maxSignedBodyBytes = 1_048_576;

    /**
     * 允许的最大时间偏移（秒），防止重放。
     */
    private long maxSkewSeconds = 300;

    /**
     * 运维操作令牌: token -> 描述.
     */
    @ToString.Exclude
    private Map<String, String> opsTokens = new LinkedHashMap<>();
    private List<AuthScope> defaultOpsScopes = new ArrayList<>(List.of(
            AuthScope.VIEW,
            AuthScope.DEVICE_CONTROL,
            AuthScope.CONFIG_MANAGE,
            AuthScope.SECURITY_MANAGE,
            AuthScope.EDGE_INGEST));
    private Map<String, List<AuthScope>> opsScopes = new LinkedHashMap<>();
    private List<AccessRule> accessRules = new ArrayList<>();
    private AuthScope defaultRequiredScope = AuthScope.VIEW;

    /**
     * 服务之间调用凭据: serviceId -> 配置.
     */
    private Map<String, ServiceClient> serviceClients = new LinkedHashMap<>();

    /**
     * 定义当前模块的业务组件。
     */
    @Data
    public static class ServiceClient {
        private boolean enabled = true;
        private boolean requireSignature = true;
        private boolean allowIpFallback;
        private long maxSkewSeconds = -1;
        private String defaultKey;
        @ToString.Exclude
        private Map<String, String> keys = new LinkedHashMap<>();
        private List<String> allowIps = new ArrayList<>();
        private List<AuthScope> scopes = new ArrayList<>(List.of(AuthScope.VIEW));

        /**
         * 解析或转换业务数据。
         */
        public String resolveSecret(String requestedVersion) {
            if (!CollectionUtils.isEmpty(keys)) {
                if (StringUtils.hasText(requestedVersion)) {
                    return keys.get(requestedVersion);
                }
                if (StringUtils.hasText(defaultKey) && keys.containsKey(defaultKey)) {
                    return keys.get(defaultKey);
                }
                return keys.values().iterator().next();
            }
            return null;
        }

        /**
         * 解析或转换业务数据。
         */
        public long resolveMaxSkew(long defaultSkewSeconds) {
            return maxSkewSeconds > 0 ? maxSkewSeconds : defaultSkewSeconds;
        }
    }

    /**
     * 定义当前模块的业务组件。
     */
    @Data
    public static class AccessRule {
        private List<String> methods = new ArrayList<>();
        private List<String> paths = new ArrayList<>();
        private AuthScope requiredScope = AuthScope.VIEW;
    }

    /**
     * 解析或转换业务数据。
     */
    public List<AuthScope> resolveOpsScopes(String label) {
        if (opsScopes.containsKey(label)) {
            List<AuthScope> configured = opsScopes.get(label);
            return configured == null ? List.of() : List.copyOf(configured);
        }
        return implicitScopes(defaultOpsScopes);
    }

    /** 默认角色、来源地址和无签名服务不可取得新增敏感权限。 */
    public static List<AuthScope> implicitScopes(List<AuthScope> scopes) {
        return scopes.stream().filter(AuthScope::permitsImplicitGrant).toList();
    }
}
