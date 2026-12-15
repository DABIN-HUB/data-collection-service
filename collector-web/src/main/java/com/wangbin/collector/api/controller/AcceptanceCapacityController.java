package com.wangbin.collector.api.controller;

import com.wangbin.collector.api.application.AcceptanceCapacityApplicationService;
import com.wangbin.collector.api.filter.RequireScope;
import com.wangbin.collector.api.filter.config.AuthScope;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 仅按需读取验收资源计数，不接受路径、负载或设备操作参数。 */
@RestController
@RequiredArgsConstructor
public class AcceptanceCapacityController {
    private final AcceptanceCapacityApplicationService capacity;

    /** 沿用运行诊断的只读权限及站点路径约束。 */
    @GetMapping("/api/monitor/acceptance/host")
    @RequireScope(AuthScope.VIEW)
    public AcceptanceCapacityApplicationService.Host host() {
        return capacity.snapshot();
    }
}
