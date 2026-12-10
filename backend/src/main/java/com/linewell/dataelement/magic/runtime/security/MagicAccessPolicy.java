package com.linewell.dataelement.magic.runtime.security;

import java.util.Set;
import org.ssssssss.magicapi.core.model.ApiInfo;

/** HTTP access declared by a Magic API resource. */
public enum MagicAccessPolicy {
    PUBLIC,
    PUBLIC_ACTION,
    SESSION_LOGIN,
    SESSION_LOGOUT,
    SESSION;

    private static final String ACCESS_OPTION = "access";
    private static final String SESSION_REQUIRED_MESSAGE = "sessionRequiredMessage";
    private static final Set<String> METHODS = Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");

    public static MagicAccessPolicy declared(ApiInfo api) {
        if (api == null || api.getOptions() == null) {
            return null;
        }
        var declarations = api.getOptions().stream()
                .filter(option -> option != null && ACCESS_OPTION.equals(option.getName()))
                .toList();
        if (declarations.isEmpty()) {
            sessionRequiredMessage(api, null);
            return null;
        }
        if (declarations.size() != 1 || !(declarations.getFirst().getValue() instanceof String value)) {
            throw new IllegalArgumentException("Magic API 访问策略必须为唯一的字符串选项");
        }
        MagicAccessPolicy policy = switch (value) {
            case "PUBLIC" -> PUBLIC;
            case "PUBLIC_ACTION" -> PUBLIC_ACTION;
            case "SESSION_LOGIN" -> SESSION_LOGIN;
            case "SESSION_LOGOUT" -> SESSION_LOGOUT;
            case "SESSION" -> SESSION;
            default -> throw new IllegalArgumentException("Magic API 访问策略类型无效");
        };
        String method = api.getMethod();
        boolean read = "GET".equals(method) || "HEAD".equals(method);
        boolean postOnly = policy == PUBLIC_ACTION || policy == SESSION_LOGIN || policy == SESSION_LOGOUT
               ;
        if (method == null || !METHODS.contains(method) || policy == PUBLIC && !read
                || postOnly && !"POST".equals(method)) {
            throw new IllegalArgumentException("Magic API 访问策略与 HTTP 方法不匹配");
        }
        sessionRequiredMessage(api, policy);
        return policy;
    }

    public static String sessionRequiredMessage(ApiInfo api, MagicAccessPolicy policy) {
        if (api == null || api.getOptions() == null) {
            return null;
        }
        var options = api.getOptions().stream()
                .filter(option -> option != null && SESSION_REQUIRED_MESSAGE.equals(option.getName()))
                .toList();
        if (options.isEmpty()) {
            return null;
        }
        if (policy != SESSION || options.size() != 1
                || !(options.getFirst().getValue() instanceof String message) || message.isBlank()) {
            throw new IllegalArgumentException("会话提示必须为 SESSION 资源上的唯一非空字符串选项");
        }
        return message;
    }
}
