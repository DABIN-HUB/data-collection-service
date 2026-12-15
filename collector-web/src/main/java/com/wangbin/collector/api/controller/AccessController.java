package com.wangbin.collector.api.controller;

import com.wangbin.collector.api.filter.AuthFilter;
import com.wangbin.collector.api.filter.RequireScope;
import com.wangbin.collector.api.filter.config.AuthScope;
import com.wangbin.collector.common.web.result.ApiResult;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 当前请求的授权预检；不接受客户端指定主体，也不枚举账户和凭据。 */
@RestController
public class AccessController {

    /** 只投影非凭据主体标识与实际范围，操作仍需逐请求核验。 */
    @GetMapping("/api/ops/access")
    @RequireScope(AuthScope.VIEW)
    public ApiResult<Access> current(@RequestAttribute(AuthFilter.ATTR_PRINCIPAL) AuthFilter.AuthPrincipal principal,
                                     HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        return ApiResult.success(new Access(principal.getActorId(), principal.getScopes().stream().sorted().toList()));
    }

    /** 对外只读授权快照，不含来源地址、签名或密钥版本。 */
    public record Access(String actorId, List<AuthScope> scopes) {
    }
}
