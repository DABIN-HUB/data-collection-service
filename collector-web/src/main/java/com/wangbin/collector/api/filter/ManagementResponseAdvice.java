package com.wangbin.collector.api.filter;

import com.wangbin.collector.common.web.result.ApiResult;
import com.wangbin.collector.core.config.persistence.ConfigurationArchives;
import com.wangbin.collector.core.config.persistence.OperationJournal.Result;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/** 响应包装成功只代表应用受理；只有具备独立完成证据时才提升结果。 */
@RestControllerAdvice
public class ManagementResponseAdvice implements ResponseBodyAdvice<Object> {
    @Override public boolean supports(MethodParameter method, Class<? extends HttpMessageConverter<?>> converter) {
        return true;
    }

    @Override public Object beforeBodyWrite(Object body, MethodParameter method, MediaType mediaType,
            Class<? extends HttpMessageConverter<?>> converter, ServerHttpRequest request, ServerHttpResponse response) {
        if (request instanceof ServletServerHttpRequest servlet && body instanceof ApiResult<?> result) {
            Result outcome = Result.ACCEPTED;
            if (!result.isSuccess()) {
                outcome = result.getMachineCode() != null && (result.getMachineCode().contains("UNKNOWN")
                        || result.getMachineCode().contains("UNCERTAIN") || result.getMachineCode().contains("TIMEOUT"))
                        ? Result.UNKNOWN : Result.FAILED;
            } else if (result.getData() instanceof ConfigurationArchives.Entry
                    || result.getData() instanceof ConfigurationArchives.Inspection) {
                outcome = Result.COMPLETED;
            }
            ManagementAuditInterceptor.result(servlet.getServletRequest(), outcome);
        }
        return body;
    }
}
