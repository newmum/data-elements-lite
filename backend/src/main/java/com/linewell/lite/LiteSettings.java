package com.linewell.lite;

import java.nio.file.Path;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("lite")
public record LiteSettings(
    Database database, String masterKey, Path driverDirectory, Nifi nifi) {
  public record Database(String url, String username, String password) {}

  public record Nifi(
      String url,
      String username,
      String password,
      String parentGroup,
      String truststore,
      String truststorePassword,
      Map<String, String> driverPaths,
      Map<String, String> jdbcEndpoints) {}
}
