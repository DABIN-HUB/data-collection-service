package com.wangbin.collector.storage.buffer;

import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.core.processor.ProcessResult;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 可回放的历史数据写入请求。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class HistoryWriteRequest {

    private String deviceId;
    private String protocolType;
    private DataPoint point;
    private ProcessResult processResult;
    private long eventTs;
    /** 暂存目标指纹；旧消息缺失时不能证明可安全跨目标补写。 */
    private String targetDigest;
    /** 仅用于队列年龄和确认归属，不替代历史表的原始事件时间和点位键。 */
    private long queuedAt;
    private String retryId;

    public HistoryWriteRequest(String deviceId, String protocolType, DataPoint point,
                               ProcessResult processResult, long eventTs) {
        this(deviceId, protocolType, point, processResult, eventTs, null, 0L, null);
    }
}
