package com.wangbin.collector.api.application;

import com.wangbin.collector.storage.buffer.HistoryRecoverySnapshot;
import com.wangbin.collector.storage.buffer.HistoryWriteBuffer;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/** 历史未装配与补写关闭分别表达；读诊断不触发补写或外部存储探测。 */
@Service
@RequiredArgsConstructor
public class HistoryBufferDiagnosticsApplicationService {
    private final ObjectProvider<HistoryWriteBuffer> buffers;

    public record Diagnostics(boolean historyEnabled, HistoryRecoverySnapshot buffer) { }

    public Diagnostics snapshot() {
        HistoryWriteBuffer buffer = buffers.getIfAvailable();
        return new Diagnostics(buffer != null, buffer == null ? null : buffer.recoverySnapshot());
    }
}
