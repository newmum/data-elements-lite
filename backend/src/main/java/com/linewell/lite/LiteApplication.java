package com.linewell.lite;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(scanBasePackages = {"com.linewell.lite", "com.linewell.dataelement"}, exclude = DataSourceAutoConfiguration.class)
@EnableConfigurationProperties(LiteSettings.class)
@EnableScheduling
public class LiteApplication {
  public static void main(String[] args) {
    SpringApplication.run(LiteApplication.class, args);
  }
}
