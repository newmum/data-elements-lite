package com.linewell.dataelement.platform.web.security;
import java.lang.annotation.*;
/** The matched MVC controller owns its external protocol access. */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
public @interface ProtocolAccess {}
