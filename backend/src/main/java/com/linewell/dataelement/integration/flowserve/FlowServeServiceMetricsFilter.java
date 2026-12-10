package com.linewell.dataelement.integration.flowserve;

import com.linewell.dataelement.platform.web.security.GlobalInterceptor;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.annotation.Order;
import com.linewell.dataelement.magic.runtime.route.RegisteredMagicFunctionInvoker;
import com.linewell.dataelement.magic.runtime.route.PublishedFlowRoutes;
import java.util.LinkedHashMap;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** 记录云梯已发布数据服务的调用结果，记录失败不得影响业务响应。 */
@Component
@Order(20)
public class FlowServeServiceMetricsFilter extends OncePerRequestFilter {
    private final RegisteredMagicFunctionInvoker functions;

    public FlowServeServiceMetricsFilter(RegisteredMagicFunctionInvoker functions) {
        this.functions = functions;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        long started = System.currentTimeMillis();
        String error = null;
        try {
            filterChain.doFilter(request, response);
        } catch (ServletException | IOException | RuntimeException exception) {
            error = exception.getMessage();
            throw exception;
        } finally {
            var match = GlobalInterceptor.matchedPublishedFlowInfo(request);
            if (match != null) {
                if(error==null&&request.getAttribute(FlowServeResponseObservation.FAILURE) instanceof String failure)error=failure;
                record(match, request, response.getStatus(), error, System.currentTimeMillis() - started);
            }
        }
    }

    private void record(PublishedFlowRoutes.Match match,
            HttpServletRequest request, int status, String error, long duration) {
        try {
            var options = new LinkedHashMap<String,Object>();
            options.put("action", "recordCall"); options.put("match", match);
            options.put("method", request.getMethod()); options.put("path", request.getRequestURI());
            options.put("status", status); options.put("durationMs", duration); options.put("error", error);
            functions.invokeOrThrow("7c34d5fce50f48a8a8eac7da11f609", java.util.Map.of("options", options));
        } catch (Exception ignored) {
            // Monitoring remains a side path and must not change the service response or exception.
        }
    }
}
