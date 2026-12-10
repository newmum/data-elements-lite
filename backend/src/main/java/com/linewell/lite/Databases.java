package com.linewell.lite;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public final class Databases {
  public final JdbcTemplate jdbc;
  public final TransactionTemplate tx;
  private final HikariDataSource pool;

  public Databases(LiteSettings settings) throws Exception {
    pool = pool(settings.database(), "baseline_lite");
    try {
      new ResourceDatabasePopulator(new ClassPathResource("sql/schema.sql")).execute(pool);
    } catch (Exception failure) {
      pool.close();
      throw failure;
    }
    jdbc = new JdbcTemplate(pool);
    tx = new TransactionTemplate(new DataSourceTransactionManager(pool));
    jdbc.setQueryTimeout(20);
    // The packaged files mirror the committed database initialization. Seed only an
    // empty installation; an existing editor's resources and account stay intact.
    try {
      boolean empty = jdbc.queryForObject("SELECT COUNT(*) FROM rm_user_t", Long.class) == 0;
      if (empty) {
        if (jdbc.queryForObject("SELECT COUNT(*) FROM api_file_t", Long.class) != 0
            || jdbc.queryForObject("SELECT COUNT(*) FROM ui_component_t", Long.class) != 0)
          throw new IllegalStateException("Incomplete installation: restore the matching initial database");
        tx.executeWithoutResult(status ->
            new ResourceDatabasePopulator(new ClassPathResource("sql/seed.sql")).execute(pool));
      }
      var nifi = settings.nifi();
      // Deployment configuration is injected from the external private profile,
      // never exported into db/init.sql. Existing operator-managed nodes win.
      if (nifi != null && nifi.url() != null && nifi.parentGroup() != null
          && !nifi.parentGroup().isBlank() && !"root".equals(nifi.parentGroup())
          && jdbc.queryForObject("SELECT COUNT(*) FROM nifi_node_t", Long.class) == 0) {
        String locations = nifi.driverPaths() == null ? "" : nifi.driverPaths().entrySet().stream()
            .filter(entry -> entry.getValue() != null && !entry.getValue().isBlank())
            .map(entry -> entry.getKey() + "=" + entry.getValue()).collect(java.util.stream.Collectors.joining("\n"));
        jdbc.update("INSERT INTO nifi_node_t (tid,network_type,network_code,node_name,node_code,base_url,root_process_group_id,auth_username,auth_password,jdbc_driver_locations,enabled,is_default,created_time,updated_time,is_del) VALUES ('lite_nifi_default','LITE','LITE','Lite 接入节点','lite_nifi_default',?,?,?,?,?,1,1,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),0)",
            nifi.url(), nifi.parentGroup(), nifi.username(), nifi.password(), locations);
      }
    } catch (RuntimeException failure) {
      pool.close();
      throw failure;
    }
  }

  public javax.sql.DataSource dataSource() { return pool; }

  private HikariDataSource pool(LiteSettings.Database value, String expected) throws Exception {
    if (value == null
        || value.url() == null
        || !value.url().matches("jdbc:mysql://[^/]+/" + expected + "(?:\\?.*)?"))
      throw new IllegalArgumentException(
          "Only the dedicated " + expected + " database is permitted");
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(value.url());
    config.setUsername(value.username());
    config.setPassword(value.password());
    config.addDataSourceProperty("rewriteBatchedStatements", "true");
    config.setPoolName("lite-" + expected);
    config.setMaximumPoolSize(8);
    config.setMinimumIdle(1);
    config.setConnectionTimeout(8000);
    config.setValidationTimeout(3000);
    var result = new HikariDataSource(config);
    try (var connection = result.getConnection()) {
      if (!expected.equals(connection.getCatalog())) {
        result.close();
        throw new IllegalArgumentException("Unexpected physical database");
      }
    }
    return result;
  }

  @PreDestroy
  void close() {
    pool.close();
  }
}
