package com.wangbin.collector.api.application.debug;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;
import java.util.Map;

/**
 * 单站部署授权，缺省关闭，重启服务生效。启用须同时声明专用非独占目标、非秘密操作者标识、
 * 本地设备 ID、规范协议、含端口的完整端点、协议选项。只可列出非敏感、允许读取的标量；
 * 每项以 pointId、地址、类型和完整解码选项精确匹配。可选 browseRoot 只允许一级浏览。
 * 不支持通配、多个目标、串口、转发地址或携带认证材料。空点表仅允许检查与连接。
 */
@ConfigurationProperties("collector.device-debug")
public record DeviceDebugGrant(boolean enabled, boolean isolatedNonExclusive, String actorId,
                               String deviceId, String protocol, String endpoint, Map<String, String> options,
                               List<Readable> readable, String browseRoot) {
    public DeviceDebugGrant {
        options = options == null ? Map.of() : Map.copyOf(options);
        readable = readable == null ? List.of() : List.copyOf(readable);
    }

    public record Readable(String pointId, String address, String dataType, Map<String, String> options) {
        public Readable {
            options = options == null ? Map.of() : Map.copyOf(options);
        }
    }
}
