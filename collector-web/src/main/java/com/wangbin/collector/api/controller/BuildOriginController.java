package com.wangbin.collector.api.controller;

import com.wangbin.collector.api.application.BuildOriginApplicationService;
import com.wangbin.collector.common.web.result.ApiResult;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 诊断页随包来源查询，沿用运维只读权限。 */
@RestController
@RequiredArgsConstructor
public class BuildOriginController {
    private final BuildOriginApplicationService service;

    @GetMapping("/api/ops/build-origin")
    public ApiResult<BuildOriginApplicationService.Summary> origin() {
        return ApiResult.success(service.read());
    }
}
