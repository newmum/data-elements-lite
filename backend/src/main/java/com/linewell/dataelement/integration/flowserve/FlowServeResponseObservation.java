package com.linewell.dataelement.integration.flowserve;

import com.linewell.dataelement.model.common.CommonResponse;
import com.linewell.dataelement.platform.web.security.GlobalInterceptor;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;
import java.util.Map;

/** Observes the existing response envelope without buffering or changing its content/status. */
@ControllerAdvice
public class FlowServeResponseObservation implements ResponseBodyAdvice<Object> {
    static final String FAILURE = FlowServeResponseObservation.class.getName()+".failure";
    @Override public boolean supports(MethodParameter type,Class<? extends HttpMessageConverter<?>> converter){return true;}
    @Override public Object beforeBodyWrite(Object body,MethodParameter type,MediaType media,
            Class<? extends HttpMessageConverter<?>> converter,ServerHttpRequest request,ServerHttpResponse response){
        if(!(request instanceof ServletServerHttpRequest servlet)
                ||GlobalInterceptor.matchedPublishedFlowInfo(servlet.getServletRequest())==null)return body;
        Object code=null;Boolean success=null;
        if(body instanceof CommonResponse<?> envelope){code=envelope.getCode();success=envelope.getSuccess();}
        else if(body instanceof Map<?,?> envelope){code=envelope.get("code");success=envelope.get("success") instanceof Boolean value?value:null;}
        if(Boolean.FALSE.equals(success)||(code instanceof Number number&&!java.util.Set.of(0,1,200).contains(number.intValue())))
            servlet.getServletRequest().setAttribute(FAILURE,"业务响应未成功"+(code instanceof Number?"（响应码 "+code+"）":""));
        return body;
    }
}
