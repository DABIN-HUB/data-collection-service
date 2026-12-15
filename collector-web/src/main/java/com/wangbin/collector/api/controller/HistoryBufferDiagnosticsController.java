package com.wangbin.collector.api.controller;

import com.wangbin.collector.api.application.HistoryBufferDiagnosticsApplicationService;
import com.wangbin.collector.api.filter.RequireScope;
import com.wangbin.collector.api.filter.config.AuthScope;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 历史暂存诊断只读入口，不允许通过接口修改目录、检查点或重放目标。 */
@RestController
@RequiredArgsConstructor
public class HistoryBufferDiagnosticsController {
    private final HistoryBufferDiagnosticsApplicationService diagnostics;

    @GetMapping("/api/monitor/history-buffer")
    @RequireScope(AuthScope.VIEW)
    public HistoryBufferDiagnosticsApplicationService.Diagnostics snapshot() {
        return diagnostics.snapshot();
    }
}
