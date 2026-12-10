package com.linewell.dataelement.platform.configuration;

import com.linewell.lite.Databases;
import com.linewell.dataelement.platform.web.security.GlobalInterceptor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import javax.sql.DataSource;
import cn.dev33.satoken.filter.SaTokenContextFilterForJakartaServlet;
import jakarta.servlet.DispatcherType;
import java.util.EnumSet;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.core.Ordered;

/** Exposes the existing dedicated pool to the retained Magic/low-code framework. */
@Configuration
public class SingleDatabaseFrameworkConfiguration implements WebMvcConfigurer {
    private final GlobalInterceptor access;
    public SingleDatabaseFrameworkConfiguration(GlobalInterceptor access) {this.access=access;}
    @Bean public DataSource dataSource(Databases database) {return database.dataSource();}
    @Bean public JdbcTemplate jdbcTemplate(Databases database) {return database.jdbc;}
    @Bean public org.springframework.transaction.support.TransactionTemplate transactionTemplate(Databases database) {return database.tx;}
    @Bean public PlatformTransactionManager transactionManager(Databases database) {return database.tx.getTransactionManager();}
    @Bean public FilterRegistrationBean<SaTokenContextFilterForJakartaServlet> sessionContextDispatches(SaTokenContextFilterForJakartaServlet filter) {
        var registration = new FilterRegistrationBean<>(filter);
        registration.setName("liteSessionContext");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 1);
        registration.setAsyncSupported(true);
        registration.setDispatcherTypes(EnumSet.of(DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR));
        return registration;
    }
    @Override public void addInterceptors(InterceptorRegistry registry) {registry.addInterceptor(access);}
}
