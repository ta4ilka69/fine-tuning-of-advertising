package com.adtune.backend.support;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

/** Temporary real database for suites that need committed concurrent transactions. */
public final class IsolatedPostgres implements AutoCloseable {

  private final String name = "safety_test_" + UUID.randomUUID().toString().replace("-", "");
  private final String user = System.getenv().getOrDefault("DB_USER", "advertising");
  private final String password = System.getenv().getOrDefault("DB_PASSWORD", "advertising");
  private String url;

  public synchronized String url() {
    if (url != null) return url;
    String admin = System.getenv("DB_TEST_URL");
    if (admin == null || !admin.startsWith("jdbc:postgresql://")) {
      throw new IllegalStateException("DB_TEST_URL must name an isolated PostgreSQL test server");
    }
    int queryAt = admin.indexOf('?');
    String address = queryAt < 0 ? admin : admin.substring(0, queryAt);
    String query = queryAt < 0 ? "" : admin.substring(queryAt);
    try (var connection = DriverManager.getConnection(admin, user, password);
        var statement = connection.createStatement()) {
      statement.execute("CREATE DATABASE " + name);
      url = address.substring(0, address.lastIndexOf('/') + 1) + name + query;
      return url;
    } catch (SQLException e) {
      throw new IllegalStateException("Could not create isolated test database", e);
    }
  }

  @Override
  public synchronized void close() throws SQLException {
    if (url == null) return;
    if (!name.matches("safety_test_[a-f0-9]{32}")) {
      throw new IllegalStateException("Refusing to drop a non-test database");
    }
    try (var connection = DriverManager.getConnection(System.getenv("DB_TEST_URL"), user, password);
        var statement = connection.createStatement()) {
      statement.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
      url = null;
    }
  }
}
