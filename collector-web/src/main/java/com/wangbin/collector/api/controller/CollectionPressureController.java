package com.wangbin.collector.api.controller;

import com.wangbin.collector.api.application.CollectionPressureApplicationService;
import com.wangbin.collector.api.filter.RequireScope;
import com.wangbin.collector.api.filter.config.AuthScope;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 独立只读压力快照，不扩展已有运行诊断响应。 */
@RestController
@RequiredArgsConstructor
public class CollectionPressureController {
    private final CollectionPressureApplicationService pressure;

    @GetMapping("/api/monitor/collection-pressure")
    @RequireScope(AuthScope.VIEW)
    public CollectionPressureApplicationService.Snapshot snapshot() {
        return pressure.snapshot();
    }
}
