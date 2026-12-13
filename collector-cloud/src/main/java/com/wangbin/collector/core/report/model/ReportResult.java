package com.wangbin.collector.core.report.model;

import lombok.Data;
import java.util.HashMap;
import java.util.Map;

/**
 * 上报结果模型
 */
@Data
public class ReportResult {
    private String pointCode;          // 点位编码
    private String targetId;           // 目标系统ID
    private boolean success;           // 是否成功
    private String errorMessage;       // 错误信息
    private long costTime;            // 耗时（毫秒）
    private Integer statusCode;       // 状态码（HTTP等）
    private String responseData;      // 响应数据
    private Map<String, Object> metadata = new HashMap<>(); // 附加信息

    // 成功结果
    /**
     * 构造标准业务结果。
     */
    public static ReportResult success(String pointCode, String targetId) {
        ReportResult result = new ReportResult();
        result.setPointCode(pointCode);
        result.setTargetId(targetId);
        result.setSuccess(true);
        result.setCostTime(0);
        return result;
    }

    // 错误结果
    /**
     * 构造标准业务结果。
     */
    public static ReportResult error(String pointCode, String errorMessage, String targetId) {
        ReportResult result = new ReportResult();
        result.setPointCode(pointCode);
        result.setTargetId(targetId);
        result.setSuccess(false);
        result.setErrorMessage(errorMessage);
        result.setCostTime(0);
        return result;
    }

    /** 协议处理器尚未发布，供直发和可靠调度判断延后；不是平台业务回执字段。 */
    private static final String DEFERRED = "deferred";

    /** 仅在尚未发送时标记延后，保留原错误和元数据。 */
    public void markDeferred() {
        addMetadata(DEFERRED, true);
    }

    /** 兼容旧处理器返回的布尔值及文本标记。 */
    public boolean deferred() {
        Object value = metadata == null ? null : metadata.get(DEFERRED);
        return Boolean.TRUE.equals(value) || (value instanceof String text && Boolean.parseBoolean(text));
    }

    // 添加元数据
    /**
     * 执行当前业务逻辑。
     */
    public void addMetadata(String key, Object value) {
        if (metadata == null) {
            metadata = new HashMap<>();
        }
        metadata.put(key, value);
    }
}