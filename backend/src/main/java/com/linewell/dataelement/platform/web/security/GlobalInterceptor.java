package com.linewell.dataelement.platform.web.security;

import cn.dev33.satoken.stp.StpUtil;
import com.linewell.lite.security.LiteMagicAuthorization;
import com.linewell.dataelement.model.common.BizException;
import com.linewell.dataelement.model.common.StatusCodeEnum;
import com.linewell.dataelement.magic.runtime.route.PublishedFlowRoutes;
import com.linewell.dataelement.magic.runtime.security.MagicAccessPolicy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.ssssssss.magicapi.core.context.RequestEntity;
import org.ssssssss.magicapi.core.context.MagicUser;
import org.ssssssss.magicapi.core.exception.MagicLoginException;
import org.ssssssss.magicapi.core.interceptor.RequestInterceptor;
import org.ssssssss.magicapi.core.model.ApiInfo;
import org.ssssssss.magicapi.core.service.impl.RequestMagicDynamicRegistry;
import org.ssssssss.magicapi.core.web.RequestHandler;
import org.ssssssss.magicapi.servlet.jakarta.MagicJakartaHttpServletRequest;
import java.util.Map;

/** Original matched-resource and refresh boundary, with a single account/session realm. */
@Component
public class GlobalInterceptor implements HandlerInterceptor, RequestInterceptor {
    private static final String VERIFIED_ACCESS=GlobalInterceptor.class.getName()+".verifiedAccess";
    private static final String MATCHED_PUBLISHED_FLOW=GlobalInterceptor.class.getName()+".matchedPublishedFlow";
    private static final String PUBLISHED_EXECUTION=GlobalInterceptor.class.getName()+".publishedExecution";
    private static final String VERIFIED_EDITOR=GlobalInterceptor.class.getName()+".verifiedEditor";
    private final ObjectProvider<RequestMagicDynamicRegistry> registry;
    private final PublishedFlowRoutes published;
    private final LiteMagicAuthorization editor;


    public GlobalInterceptor(ObjectProvider<RequestMagicDynamicRegistry> registry, PublishedFlowRoutes published, LiteMagicAuthorization editor) { this.registry=registry; this.published=published; this.editor=editor; }

    @Override
    public boolean preHandle(HttpServletRequest request,HttpServletResponse response,Object handler) {
        request.removeAttribute(VERIFIED_ACCESS);
        request.removeAttribute(MATCHED_PUBLISHED_FLOW);
        request.removeAttribute(VERIFIED_EDITOR);
        if (request.getRequestURI().startsWith("/api/web")) {
            // The native editor serves its login shell publicly and authorizes
            // resource operations through AuthorizationInterceptor.requireLogin.
            try {
                var user = editor.getUserByToken(request.getHeader("Magic-Token"));
                StpUtil.setTokenValueToStorage(user.getToken());
                request.setAttribute(VERIFIED_EDITOR, user);
            } catch (MagicLoginException ignored) { }
            return true;
        }
        if (!(handler instanceof HandlerMethod method) || !RequestHandler.class.isAssignableFrom(method.getBeanType())) return true;
        var api=registry.getObject().getApiInfoFromRequest(new MagicJakartaHttpServletRequest(request,null));
        AccessMatch match=declared(api);
        if (match.published()!=null) request.setAttribute(MATCHED_PUBLISHED_FLOW,match.published());
        authorize(match);
        request.setAttribute(VERIFIED_ACCESS,match);
        return true;
    }

    @Override
    public Object preHandle(RequestEntity entity) {
        if (entity.getRequest()!=null && entity.getRequest().getRequest() instanceof HttpServletRequest request) {
            request.removeAttribute(PUBLISHED_EXECUTION);
            AccessMatch execution=declared(entity.getApiInfo());
            AccessMatch prior=request.getAttribute(VERIFIED_ACCESS) instanceof AccessMatch value?value:null;
            if (prior==null && request.getAttribute(VERIFIED_EDITOR) instanceof MagicUser user
                    && StpUtil.isLogin() && user.getId().equals(StpUtil.getLoginIdAsString())) {
                authorize(execution);
                prior=execution;
                request.setAttribute(VERIFIED_ACCESS, execution);
            }
            if (!execution.equals(prior)) {
                authorize(execution);
                throw new SecurityException(prior==null?"接口访问策略未在入口校验":"接口访问策略已变更，请重新请求");
            }
            if (execution.policy()==MagicAccessPolicy.SESSION && !StpUtil.isLogin())
                return ResponseEntity.ok(Map.of("code",401,"msg",execution.message()==null?"登录已失效，请重新登录":execution.message(),"success",false));
            if (execution.published()!=null) request.setAttribute(PUBLISHED_EXECUTION,entity);
        }
        return null;
    }

    private AccessMatch declared(ApiInfo api) {
        var policy=MagicAccessPolicy.declared(api);
        return new AccessMatch(api==null?null:api.getId(),policy,MagicAccessPolicy.sessionRequiredMessage(api,policy),published.match(api));
    }

    private static void authorize(AccessMatch match) {
        var access=match.policy();
        boolean allowed=access==MagicAccessPolicy.PUBLIC || access==MagicAccessPolicy.PUBLIC_ACTION
                || access==MagicAccessPolicy.SESSION_LOGIN || access==MagicAccessPolicy.SESSION_LOGOUT
                || access==MagicAccessPolicy.SESSION && match.message()!=null || StpUtil.isLogin();
        if (!allowed) throw new BizException(StatusCodeEnum.BASELINE_NOLOGIN,"未登录或登录已过期");
    }

    public static PublishedFlowRoutes.Match matchedPublishedFlowInfo(HttpServletRequest request) {
        return request.getAttribute(MATCHED_PUBLISHED_FLOW) instanceof PublishedFlowRoutes.Match match?match:null;
    }
    public static boolean isPublishedFlowExecution(RequestEntity entity) {
        return entity!=null && entity.getRequest()!=null && entity.getRequest().getRequest() instanceof HttpServletRequest request && request.getAttribute(PUBLISHED_EXECUTION)==entity;
    }
    private record AccessMatch(String resourceId,MagicAccessPolicy policy,String message,PublishedFlowRoutes.Match published) {}
}
