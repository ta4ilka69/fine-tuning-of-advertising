package com.adtune.backend.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.adtune.backend.config.DatabaseMigrationConfig;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Real PostgreSQL upgrade tests. Every test creates a separate temporary database;
 * the database named in DB_TEST_URL is only used to create/drop those databases.
 * Fixtures are immutable snapshots of unversioned releases 8366bb3 and 91898b8.
 */
@EnabledIfEnvironmentVariable(named = "DB_TEST_URL", matches = ".+")
class DatabaseMigrationIntegrationTest {

  private static final String USER = System.getenv().getOrDefault("DB_USER", "advertising");
  private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "advertising");
  private static final String CUSTOM_INSTRUCTION = "Особые условия агента: мебель остаётся, без комиссии.";
  private static final List<String> DATA_TABLES =
      List.of("users", "session", "channel", "channel_version", "listing", "photo", "file_cleanup");

  private String databaseName;
  private String databaseUrl;

  @BeforeEach
  void createIsolatedDatabase() throws SQLException {
    String adminUrl = System.getenv("DB_TEST_URL");
    assertThat(adminUrl).startsWith("jdbc:postgresql://");
    databaseName = "migration_case_" + UUID.randomUUID().toString().replace("-", "");
    int queryAt = adminUrl.indexOf('?');
    String address = queryAt < 0 ? adminUrl : adminUrl.substring(0, queryAt);
    String query = queryAt < 0 ? "" : adminUrl.substring(queryAt);
    databaseUrl = address.substring(0, address.lastIndexOf('/') + 1) + databaseName + query;
    try (Connection connection = DriverManager.getConnection(adminUrl, USER, PASSWORD);
        var statement = connection.createStatement()) {
      statement.execute("CREATE DATABASE " + databaseName);
    }
  }

  @AfterEach
  void dropOnlyThisTestsDatabase() throws SQLException {
    if (databaseName == null) {
      return;
    }
    if (!databaseName.matches("migration_case_[a-f0-9]{32}")) {
      throw new IllegalStateException("Refusing to drop a non-test database");
    }
    try (Connection connection = DriverManager.getConnection(System.getenv("DB_TEST_URL"), USER, PASSWORD);
        var statement = connection.createStatement()) {
      statement.execute("DROP DATABASE IF EXISTS " + databaseName + " WITH (FORCE)");
    }
  }

  @Test
  void emptyDatabaseGetsSchemaAndSeedsAndRestartDoesNotChangeThem() throws Exception {
    migrate();

    assertThat(strings("SELECT name FROM channel ORDER BY name"))
        .containsExactlyInAnyOrder("Telegram", "Авито", "ЦИАН");
    assertThat(strings("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank"))
        .containsExactly("1", "2", "3", "4", "5");
    assertPhotoAnalysisColumnsAcceptDataAndEnforcePair();
    Map<String, List<String>> data = snapshot(false);
    List<String> history = history();

    migrate();

    assertThat(snapshot(false)).isEqualTo(data);
    assertThat(history()).isEqualTo(history);
  }

  @Test
  void legacyUpgradePreservesUsersPhotosResultsAndCustomChannelVersions() throws Exception {
    fixture("legacy-schema.sql");
    fixture("legacy-seed.sql");
    fixture("preserved-data.sql");
    Map<String, List<String>> before = snapshot(true);

    migrate();

    assertThat(snapshot(true)).isEqualTo(before);
    assertPhotoCorrectionStateInitialized();
    assertThat(strings("SELECT description FROM photo")).containsExactly((String) null);
    assertCustomChannelStillCurrent();
    assertPhotoAnalysisColumnsAcceptDataAndEnforcePair();
    assertRestartPreservesDataAndHistory();
  }

  @Test
  void currentUnversionedDatabaseKeepsExistingAnalysisAndCustomPrompts() throws Exception {
    fixture("current-schema.sql");
    fixture("current-seed.sql");
    fixture("preserved-data.sql");
    execute("UPDATE photo SET description = 'Кухня с окном справа', "
        + "improvement_type = 'clutter', edit_instruction = 'Убрать пустую коробку справа'");
    Map<String, List<String>> before = snapshot(false);

    migrate();

    assertThat(snapshot(false)).isEqualTo(before);
    assertPhotoCorrectionStateInitialized();
    assertCustomChannelStillCurrent();
    assertRestartPreservesDataAndHistory();
  }

  @Test
  void version3FlywayDatabaseUpgradesToVersion4WithoutChangingExistingRows() throws Exception {
    DatabaseMigrationConfig.migrate(Flyway.configure()
        .dataSource(databaseUrl, USER, PASSWORD)
        .locations("classpath:db/migration")
        .target("3")
        .load());
    fixture("preserved-data.sql");
    execute("UPDATE photo SET description = 'Кухня до V4', improvement_type = 'clutter', "
        + "edit_instruction = 'Убрать коробку до V4'");
    Map<String, List<String>> before = snapshot(false);

    migrate();

    assertThat(snapshot(false)).isEqualTo(before);
    assertThat(strings("SELECT sort_order::text || ':' || COALESCE(archive_for_id::text, 'active') "
        + "FROM photo ORDER BY listing_id,id")).containsExactly("0:active");
    assertThat(strings("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank"))
        .containsExactly("1", "2", "3", "4", "5");
    Map<String, List<String>> after = snapshot(false);
    List<String> history = history();
    migrate();
    assertThat(snapshot(false)).isEqualTo(after);
    assertThat(history()).isEqualTo(history);
    assertThat(strings("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank"))
        .containsExactly("1", "2", "3", "4", "5");
  }

  @Test
  void version4FlywayDatabaseUpgradesToVersion5WithoutChangingExistingRows() throws Exception {
    DatabaseMigrationConfig.migrate(Flyway.configure()
        .dataSource(databaseUrl, USER, PASSWORD)
        .locations("classpath:db/migration")
        .target("4")
        .load());
    fixture("preserved-data.sql");
    execute("UPDATE photo SET description = 'Кухня до V5', improvement_type = 'clutter', "
        + "edit_instruction = 'Убрать коробку до V5'");
    execute("INSERT INTO photo_correction(id,listing_id,source_photo_id,improvement_type,instruction,status,"
        + "created_at,deadline_at,completed_at,preview_file_key,preview_mime_type,preview_size_bytes) VALUES "
        + "('77777777-7777-4777-8777-777777777777','55555555-5555-4555-8555-555555555555',"
        + "'66666666-6666-4666-8666-666666666666','clutter','Убрать вазу','ready',"
        + "'2026-11-20T10:00:00Z','2026-11-20T10:05:00Z','2026-11-20T10:01:00Z',"
        + "'correction/old-preview.png','image/png',42)");
    execute("UPDATE listing SET photo_correction_id='77777777-7777-4777-8777-777777777777', "
        + "photo_correction_revision=8 WHERE id='55555555-5555-4555-8555-555555555555'");
    Map<String, List<String>> before = snapshot(false);

    migrate();

    assertThat(snapshot(false)).isEqualTo(before);
    assertThat(strings("SELECT photo_correction_id::text || ':' || photo_correction_revision::text "
        + "FROM listing WHERE id='55555555-5555-4555-8555-555555555555'"))
        .containsExactly("77777777-7777-4777-8777-777777777777:8");
    assertThat(strings("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank"))
        .containsExactly("1", "2", "3", "4", "5");
    assertThat(strings("SELECT column_name FROM information_schema.columns WHERE table_schema='public' "
        + "AND table_name='photo_correction' AND column_name='execution_started_at'"))
        .containsExactly("execution_started_at");
    assertThat(strings("SELECT status || ':' || instruction || ':' || preview_file_key || ':' || "
        + "preview_mime_type || ':' || preview_size_bytes FROM photo_correction"))
        .containsExactly("ready:Убрать вазу:correction/old-preview.png:image/png:42");
    assertThat(strings("SELECT state FROM photo_correction_artifact WHERE file_key='correction/old-preview.png'"))
        .containsExactly("retained");
    assertThat(strings("SELECT photo_correction_revision::text FROM listing WHERE id="
        + "'55555555-5555-4555-8555-555555555555'"))
        .containsExactly("8");
    assertThat(strings("SELECT photo_correction_id::text FROM listing WHERE id="
        + "'55555555-5555-4555-8555-555555555555'"))
        .containsExactly("77777777-7777-4777-8777-777777777777");
    assertThat(strings("SELECT execution_started_at IS NULL FROM photo_correction"))
        .containsExactly("t");
    Map<String, List<String>> after = snapshot(false);
    List<String> history = history();
    migrate();
    assertThat(snapshot(false)).isEqualTo(after);
    assertThat(history()).isEqualTo(history);
  }

  @Test
  void simultaneousStartsAdoptLegacySchemaOnlyOnce() throws Exception {
    fixture("legacy-schema.sql");
    fixture("legacy-seed.sql");
    fixture("preserved-data.sql");
    Map<String, List<String>> before = snapshot(true);
    CountDownLatch start = new CountDownLatch(1);

    try (var executor = Executors.newFixedThreadPool(2)) {
      var first = executor.submit(() -> { start.await(); migrate(); return null; });
      var second = executor.submit(() -> { start.await(); migrate(); return null; });
      start.countDown();
      first.get(30, TimeUnit.SECONDS);
      second.get(30, TimeUnit.SECONDS);
    }

    assertThat(snapshot(true)).isEqualTo(before);
    assertPhotoCorrectionStateInitialized();
    assertRestartPreservesDataAndHistory();
  }

  @Test
  void unusedObjectInOtherwiseEmptyPublicSchemaIsRejectedWithoutHistory() throws SQLException {
    execute("CREATE COLLATION public.custom_collation FROM pg_catalog.\"C\"");

    assertThatThrownBy(this::migrate).isInstanceOf(IllegalStateException.class);

    assertThat(strings("SELECT to_regclass('public.flyway_schema_history')::text"))
        .containsExactly((String) null);
    assertThat(strings("SELECT collname FROM pg_collation c JOIN pg_namespace n ON n.oid=c.collnamespace "
        + "WHERE n.nspname='public'"))
        .containsExactly("custom_collation");
    assertThat(strings("SELECT relname FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace "
        + "WHERE n.nspname='public'"))
        .isEmpty();
  }

  @ParameterizedTest(name = "unknown unversioned schema: {0}")
  @ValueSource(strings = {
      "CREATE TABLE unexpected_table (id integer PRIMARY KEY, payload text); "
          + "INSERT INTO unexpected_table VALUES (7, 'must survive')",
      "ALTER TABLE photo ADD COLUMN description text",
      "ALTER TYPE photo_quality ADD VALUE 'unexpected_quality'",
      "ALTER TABLE session DROP CONSTRAINT session_user_id_fkey",
      "ALTER TABLE photo DROP CONSTRAINT photo_size_bytes_check",
      "DROP TRIGGER photo_queue_file_cleanup ON photo",
      "ALTER TABLE photo ALTER COLUMN file_name TYPE varchar(100)"
  })
  void unknownSchemaIsRejectedBeforeWritingHistoryOrChangingData(String change) throws Exception {
    fixture("legacy-schema.sql");
    fixture("legacy-seed.sql");
    fixture("preserved-data.sql");
    execute(change);
    Map<String, List<String>> before = snapshot(true);
    List<String> schema = schemaSnapshot();
    List<String> enums = enumSnapshot();

    assertThatThrownBy(this::migrate).isInstanceOf(IllegalStateException.class);

    assertThat(strings("SELECT to_regclass('public.flyway_schema_history')::text"))
        .containsExactly((String) null);
    assertThat(snapshot(true)).isEqualTo(before);
    assertThat(schemaSnapshot()).isEqualTo(schema);
    assertThat(enumSnapshot()).isEqualTo(enums);
    if (change.startsWith("CREATE TABLE")) {
      assertThat(strings("SELECT payload FROM unexpected_table")).containsExactly("must survive");
    }
  }

  private void migrate() {
    DatabaseMigrationConfig.migrate(Flyway.configure()
        .dataSource(databaseUrl, USER, PASSWORD)
        .locations("classpath:db/migration")
        .load());
  }

  private void assertRestartPreservesDataAndHistory() throws SQLException {
    Map<String, List<String>> after = snapshot(false);
    List<String> history = history();
    migrate();
    assertThat(snapshot(false)).isEqualTo(after);
    assertThat(history()).isEqualTo(history);
    assertThat(strings("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank"))
        .containsExactly("2", "3", "4", "5");
  }

  private void assertCustomChannelStillCurrent() throws SQLException {
    assertThat(strings("SELECT v.instruction FROM channel c JOIN channel_version v "
        + "ON v.id = c.current_version_id WHERE c.name = 'ЦИАН'"))
        .containsExactly(CUSTOM_INSTRUCTION);
    assertThat(strings("SELECT is_active::text FROM channel WHERE name = 'Авито'"))
        .containsExactly("false");
  }

  private void assertPhotoAnalysisColumnsAcceptDataAndEnforcePair() throws SQLException {
    assertThat(strings("SELECT column_name FROM information_schema.columns WHERE table_schema='public' "
        + "AND table_name='photo' AND column_name IN ('description','improvement_type','edit_instruction') "
        + "ORDER BY column_name"))
        .containsExactly("description", "edit_instruction", "improvement_type");
    assertThat(strings("SELECT enumlabel FROM pg_enum WHERE enumtypid='photo_improvement'::regtype "
        + "ORDER BY enumsortorder")).containsExactly("clutter");
    execute("INSERT INTO users(login,password_hash) VALUES ('new.test.user','hash'); "
        + "INSERT INTO listing(user_id) SELECT id FROM users WHERE login='new.test.user'; "
        + "INSERT INTO photo(listing_id,s3_key,file_name,mime_type,size_bytes,description,"
        + "improvement_type,edit_instruction) SELECT id,'test/new.png','new.png','image/png',42,"
        + "'Кухня','clutter','Убрать пустой пакет' FROM listing WHERE user_id = "
        + "(SELECT id FROM users WHERE login='new.test.user')");
    assertThatThrownBy(() -> execute("UPDATE photo SET edit_instruction=NULL WHERE s3_key='test/new.png'"))
        .isInstanceOf(SQLException.class)
        .satisfies(error -> assertThat(((SQLException) error).getSQLState()).isEqualTo("23514"));
  }

  private Map<String, List<String>> snapshot(boolean omitNewPhotoFields) throws SQLException {
    Map<String, List<String>> data = new LinkedHashMap<>();
    for (String table : DATA_TABLES) {
      String json = "to_jsonb(t)";
      if (table.equals("photo")) {
        json += " - 'sort_order' - 'archive_for_id'";
        if (omitNewPhotoFields) json += " - 'description' - 'improvement_type' - 'edit_instruction'";
      }
      if (table.equals("listing")) {
        json += " - 'photo_correction_id' - 'photo_correction_revision'";
      }
      data.put(table, strings("SELECT (" + json + ")::text FROM public.\"" + table
          + "\" t ORDER BY (" + json + ")::text"));
    }
    return data;
  }

  private void assertPhotoCorrectionStateInitialized() throws SQLException {
    assertThat(strings("SELECT COALESCE(photo_correction_id::text, 'null') || ':' || photo_correction_revision::text "
        + "FROM listing ORDER BY id")).containsExactly("null:0");
    assertThat(strings("SELECT sort_order::text || ':' || COALESCE(archive_for_id::text, 'active') "
        + "FROM photo ORDER BY listing_id,id")).containsExactly("0:active");
    assertThat(strings("SELECT count(*)::text FROM photo_correction")).containsExactly("0");
  }

  private List<String> history() throws SQLException {
    return strings("SELECT to_jsonb(h)::text FROM flyway_schema_history h ORDER BY installed_rank");
  }

  private List<String> schemaSnapshot() throws SQLException {
    return strings("SELECT c.relname || ':' || a.attname || ':' || "
        + "format_type(a.atttypid,a.atttypmod) || ':' || a.attnotnull::text "
        + "FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace "
        + "JOIN pg_attribute a ON a.attrelid=c.oid WHERE n.nspname='public' "
        + "AND c.relkind='r' AND a.attnum>0 AND NOT a.attisdropped ORDER BY c.relname,a.attnum");
  }

  private List<String> enumSnapshot() throws SQLException {
    return strings("SELECT t.typname || ':' || e.enumlabel FROM pg_type t "
        + "JOIN pg_namespace n ON n.oid=t.typnamespace JOIN pg_enum e ON e.enumtypid=t.oid "
        + "WHERE n.nspname='public' ORDER BY t.typname,e.enumsortorder");
  }

  private List<String> strings(String sql) throws SQLException {
    try (Connection connection = DriverManager.getConnection(databaseUrl, USER, PASSWORD);
        var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
      List<String> result = new ArrayList<>();
      while (rows.next()) {
        result.add(rows.getString(1));
      }
      return result;
    }
  }

  private void fixture(String name) throws IOException, SQLException {
    try (var stream = getClass().getResourceAsStream("/db/migration-fixtures/" + name)) {
      if (stream == null) {
        throw new IOException("Missing migration fixture: " + name);
      }
      execute(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  private void execute(String sql) throws SQLException {
    try (Connection connection = DriverManager.getConnection(databaseUrl, USER, PASSWORD);
        var statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }
}
