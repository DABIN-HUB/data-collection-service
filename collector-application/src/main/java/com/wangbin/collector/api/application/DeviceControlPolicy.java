package com.wangbin.collector.api.application;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

import java.util.List;
import java.util.Set;

/** 站点控制策略，重启应用生效；独立于业务配置和启停权限。未明确启用或没有精确授权一律拒绝。 */
@Getter
@Setter
@Component
@Validated
@ConfigurationProperties(prefix = "collector.control")
public class DeviceControlPolicy {
    /** 可选总开关，默认关闭。 */
    private boolean enabled;

    /** 可选白名单，默认空，不展开通配符，不跨条目拼接批量权限。 */
    @Valid
    @NotNull
    @Size(max = 1024)
    private List<@NotNull Grant> grants = List.of();

    /** 每项必填主体和本地设备；点位 ID 集合与连接诊断分别选配，缺省不允许。 */
    public record Grant(@NotBlank String actorId, @NotBlank String deviceId,
                        Set<@NotBlank String> pointIds, boolean diagnostic) {
        boolean matches(String actor, String device) {
            return actorId.equals(actor) && deviceId.equals(device);
        }
    }
}
