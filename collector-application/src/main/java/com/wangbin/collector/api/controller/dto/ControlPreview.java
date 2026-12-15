package com.wangbin.collector.api.controller.dto;

import java.util.List;

/** 短效确认预览，仅对当前主体返回。confirmation 是一次性凭据，不能用作审计关联号。 */
public record ControlPreview(String operationId, String confirmation, long validForMs, String actorId,
                             String deviceId, String protocol, Action action, Revision revision,
                             String command, Integer unitId, List<Point> points) {
    /** 禁止通用日志把确认凭据、拟写值及缓存观测拼入消息。 */
    @Override public String toString() { return "控制预览[" + operationId + ", " + action + "]"; }

    /** 由路由决定，不能由客户端改写。 */
    public enum Action { SINGLE, BATCH, COMMAND }

    /** 持久修订与运行版本分别校验；字符串避免浏览器丢失长整型精度。 */
    public record Revision(String persistedRevision, String configVersion, String generation, String runtimeStartedAt) {
    }

    /** 仅展示标量观测，不返回完整缓存、扩展配置或连接参数。 */
    public record Point(String pointId, String address, int unitId, String dataType, Object requestedValue,
                        boolean readback, Object currentValue, String quality, boolean stale, Long sampledAt) {
    }
}
