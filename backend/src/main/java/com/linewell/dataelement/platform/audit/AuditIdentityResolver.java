package com.linewell.dataelement.platform.audit;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** Servlet identity boundary for the single authenticated workspace. */
public final class AuditIdentityResolver {
    private AuditIdentityResolver() {}

    public static HttpServletRequest request() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                ? attributes.getRequest() : null;
    }

    public static boolean protectsIdentityParameters(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path != null && (path.startsWith("/portal/sso/auth/") || path.startsWith("/sym/user/account/"));
    }
}
