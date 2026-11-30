package com.adtune.backend.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Set;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.Configuration;
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ClassPathResource;

/**
 * Adopts only the two published pre-Flyway schemas; unknown databases are left untouched.
 * Flyway owns all subsequent changes, including initialization of a fresh database.
 */
@org.springframework.context.annotation.Configuration
public class DatabaseMigrationConfig {

  // Shared by all app instances in the same database; held through baseline + migrate.
  private static final long MIGRATION_LOCK = 0x416454756E654442L;
  private static final Set<String> KNOWN_SCHEMAS = Set.of(
      "c06697b9e34d8ea1a3cc79f94601b7beff727d001c07fc5e066fe709faf73b82", // 8366bb3
      "7cf69e3550261c31176788c9d8a575ea35d65c948f933e8e5efac1d6e41f3bd4"); // 91898b8

  @Bean
  public FlywayMigrationStrategy databaseMigrationStrategy() {
    return DatabaseMigrationConfig::migrate;
  }

  /** Public for upgrade tests that use an isolated real PostgreSQL database. */
  public static void migrate(Flyway configuredFlyway) {
    Configuration settings = configuredFlyway.getConfiguration();
    if (settings.getDefaultSchema() != null && !"public".equals(settings.getDefaultSchema())
        || settings.getSchemas().length > 1
        || settings.getSchemas().length == 1 && !"public".equals(settings.getSchemas()[0])
        || !"flyway_schema_history".equals(settings.getTable())
        || settings.isBaselineOnMigrate()) {
      throw new IllegalStateException("Database migrations require public schema, the standard "
          + "history table and baseline-on-migrate=false.");
    }
    Flyway flyway = Flyway.configure().configuration(settings)
        .defaultSchema("public").schemas("public").baselineVersion("2")
        .baselineDescription("Adopt verified pre-Flyway schema")
        .baselineOnMigrate(false).cleanDisabled(true).load();
    try (Connection connection = settings.getDataSource().getConnection();
        Statement statement = connection.createStatement()) {
      statement.execute("SET search_path TO pg_catalog, public");
      try (ResultSet result = statement.executeQuery("""
          SELECT current_setting('server_version_num')::integer >= 180000
              AND to_regprocedure('pg_catalog.uuidv7()') IS NOT NULL
          """)) {
        result.next();
        if (!result.getBoolean(1)) {
          throw new IllegalStateException("Database migrations require PostgreSQL 18+ with uuidv7().");
        }
      }
      statement.execute("SELECT pg_advisory_lock(" + MIGRATION_LOCK + ")");
      try {
        boolean hasHistory;
        try (ResultSet result = statement.executeQuery(
            "SELECT to_regclass('public.flyway_schema_history') IS NOT NULL")) {
          result.next();
          hasHistory = result.getBoolean(1);
        }
        if (!hasHistory) {
          String fingerprint;
          try (ResultSet result = statement.executeQuery(fingerprintSql())) {
            result.next();
            fingerprint = result.getString(1);
          }
          if (fingerprint != null) {
            if (!KNOWN_SCHEMAS.contains(fingerprint)) {
              throw new IllegalStateException("Unknown database schema: refusing adoption. "
                  + "No migration history was created and no application data was changed. "
                  + "Compare public schema with supported snapshots before upgrading. "
                  + "Fingerprint: " + fingerprint);
            }
            // Skip initial schema AND seed; existing channel versions must remain unchanged.
            flyway.baseline();
          }
        }
        flyway.migrate();
      } finally {
        statement.execute("SELECT pg_advisory_unlock(" + MIGRATION_LOCK + ")");
      }
    } catch (SQLException e) {
      throw new IllegalStateException("Could not inspect or migrate PostgreSQL schema.", e);
    }
  }

  private static String fingerprintSql() {
    try {
      return new ClassPathResource("db/adoption-fingerprint.sql")
          .getContentAsString(StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new IllegalStateException("Missing schema adoption fingerprint query.", e);
    }
  }
}
