package com.wangbin.collector.api.controller;

import com.wangbin.collector.api.application.AcquisitionDiagnosticsApplicationService;
import com.wangbin.collector.api.filter.RequireScope;
import com.wangbin.collector.api.filter.config.AuthScope;
import com.wangbin.collector.monitor.metrics.ConsoleRuntimeStatusSnapshot;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 在一次只读请求中返回所有当前运行设备的时间与周期观测。 */
@RestController
@RequiredArgsConstructor
public class AcquisitionDiagnosticsController {
    private final AcquisitionDiagnosticsApplicationService diagnostics;

    @GetMapping("/api/monitor/acquisition")
    @RequireScope(AuthScope.VIEW)
    public ConsoleRuntimeStatusSnapshot.AcquisitionDetail acquisition() {
        return diagnostics.snapshot();
    }
}
