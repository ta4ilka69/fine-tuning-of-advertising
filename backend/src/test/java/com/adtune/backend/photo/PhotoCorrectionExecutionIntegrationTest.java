package com.adtune.backend.photo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atMostOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.adtune.backend.ai.PhotoCorrectionClient;
import com.adtune.backend.auth.AuthService;
import com.adtune.backend.db.AppUser;
import com.adtune.backend.db.PhotoImprovement;
import com.adtune.backend.photo.correction.CorrectionStatus;
import com.adtune.backend.photo.correction.PhotoCorrectionExecutionService;
import com.adtune.backend.photo.correction.PhotoCorrectionRepository;
import com.adtune.backend.photo.correction.PhotoCorrectionStateService;
import com.adtune.backend.support.IsolatedPostgres;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import jakarta.servlet.http.Cookie;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Real PostgreSQL execution claims, artifact reservations, recovery and timeout behavior. */
@SpringBootTest(properties = {"adtune.ai-tasks.async=true", "photo.correction-timeout=5m"})
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "DB_TEST_URL", matches = ".+")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PhotoCorrectionExecutionIntegrationTest {
  private static final IsolatedPostgres DATABASE = new IsolatedPostgres();
  private static final String DATA = "{\"deal\":{\"type\":\"sale\",\"price\":1},"
      + "\"object\":{\"type\":\"flat\",\"totalArea\":1,\"roomsCount\":1},"
      + "\"location\":{\"address\":\"Москва\"}}";

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) {
    properties.add("spring.datasource.url", DATABASE::url);
  }

  @AfterAll
  static void closeDatabase() throws Exception { DATABASE.close(); }

  @Autowired JdbcTemplate jdbc;
  @Autowired AuthService auth;
  @Autowired PhotoCorrectionExecutionService execution;
  @Autowired PhotoCorrectionStateService state;
  @Autowired PhotoCorrectionRepository corrections;
  @Autowired FileCleanupJob cleanupJob;
  @Autowired PlatformTransactionManager transactionManager;
  @Autowired MockMvc mockMvc;
  @MockitoBean PhotoCorrectionClient client;
  @MockitoBean PhotoStorage storage;
  @MockitoBean(name = "photoCorrectionExecutor") ExecutorService executor;

  private UUID userId;
  private UUID listingId;
  private UUID photoId;
  private AppUser owner;
  private String sessionToken;
  private final List<Runnable> queued = new ArrayList<>();

  @BeforeEach
  void setUp() {
    jdbc.update("DELETE FROM users");
    jdbc.update("DELETE FROM file_cleanup");
    queued.clear();
    var login = auth.register("corr.exec." + UUID.randomUUID().toString().substring(0, 8), "long-password-12");
    owner = login.user();
    sessionToken = login.token();
    userId = owner.getId();
    listingId = UUID.randomUUID();
    photoId = UUID.randomUUID();
    jdbc.update("INSERT INTO listing(id,user_id,version,status,data) VALUES (?,?,2,'draft',?::jsonb)",
        listingId, userId, DATA);
    jdbc.update("""
        INSERT INTO photo(id,listing_id,s3_key,thumbnail_s3_key,file_name,mime_type,size_bytes,
          status,quality,quality_reason,scene,improvement_type,edit_instruction)
        VALUES (?,?,?,?, 'source.png','image/png',42,'ready','good','Резкий кадр','Гостиная',
          'clutter','Убрать коробку справа.')
        """, photoId, listingId, "source/" + photoId + ".png", "thumb/" + photoId + ".jpg");
    when(client.isConfigured()).thenReturn(true);
    when(executor.submit(any(Runnable.class))).thenAnswer(call -> {
      queued.add(call.getArgument(0));
      return null;
    });
    when(storage.load(anyString())).thenReturn(png());
    when(storage.store(anyString(), any())).thenAnswer(call -> call.getArgument(0));
    when(client.edit(any(), anyString(), anyString()))
        .thenReturn(new PhotoCorrectionClient.CorrectedImage(png()));
  }

  @Test
  void startDispatchesOnlyAfterCommitAndWorkerReadyLeavesListingBusinessStateUntouched() {
    UUID id = UUID.randomUUID();
    String before = listingSnapshot();
    var correction = execution.start(listingId, userId, photoId, command(id));
    assertThat(correction.getStatus()).isEqualTo(CorrectionStatus.processing);
    assertThat(queued).hasSize(1);
    assertThat(execution.recoverUnclaimed()).isEqualTo(1);
    assertThat(queued).hasSize(1); // the in-process queue coalesces recovery dispatch
    queued.removeFirst().run();

    var ready = corrections.findById(id).orElseThrow();
    assertThat(ready.getStatus()).isEqualTo(CorrectionStatus.ready);
    assertThat(ready.getPreviewMimeType()).isEqualTo("image/png");
    assertThat(ready.getPreviewFileKey()).startsWith("correction/" + id + "/");
    assertThat(jdbc.queryForObject("SELECT state FROM photo_correction_artifact WHERE file_key=?",
        String.class, ready.getPreviewFileKey())).isEqualTo("retained");
    assertThat(jdbc.queryForObject("SELECT execution_started_at IS NOT NULL FROM photo_correction WHERE id=?",
        Boolean.class, id)).isTrue();
    assertThat(listingSnapshot()).isEqualTo(before);
    assertThat(jdbc.queryForObject("SELECT photo_correction_revision FROM listing WHERE id=?", Long.class, listingId))
        .isEqualTo(1L);
    verify(client).edit(any(), org.mockito.ArgumentMatchers.eq("image/png"),
        org.mockito.ArgumentMatchers.eq("Убрать коробку справа."));
  }

  @Test
  void rolledBackStartDoesNotQueueWork() {
    UUID id = UUID.randomUUID();
    new TransactionTemplate(transactionManager).execute(status -> {
      execution.start(listingId, userId, photoId, command(id));
      status.setRollbackOnly();
      return null;
    });
    assertThat(queued).isEmpty();
    assertThat(corrections.findById(id)).isEmpty();
    verify(client, atMostOnce()).edit(any(), anyString(), anyString());
  }

  @Test
  void unclaimedWorkRecoversAfterRestartWhileClaimedWorkIsNeverResubmitted() {
    UUID unclaimed = UUID.randomUUID();
    state.start(listingId, userId, photoId, command(unclaimed));
    assertThat(execution.recoverUnclaimed()).isEqualTo(1);
    assertThat(queued).hasSize(1);
    queued.removeFirst().run();

    assertThat(execution.recoverUnclaimed()).isZero();
    assertThat(corrections.findById(unclaimed).orElseThrow().getStatus()).isEqualTo(CorrectionStatus.ready);

    UUID claimed = UUID.randomUUID();
    state.discard(listingId, userId, unclaimed, 2);
    state.start(listingId, userId, photoId, command(claimed, 2));
    jdbc.update("UPDATE photo_correction SET execution_started_at=clock_timestamp() WHERE id=?", claimed);
    assertThat(jdbc.queryForObject("SELECT execution_started_at IS NOT NULL FROM photo_correction WHERE id=?",
        Boolean.class, claimed)).isTrue();
    assertThat(execution.recoverUnclaimed()).isZero();
    execution.execute(claimed);
    verify(client, atMostOnce()).edit(any(), anyString(), anyString());
  }

  @Test
  void concurrentClaimsMakeOnlyOneProviderCall() throws Exception {
    UUID id = UUID.randomUUID();
    state.start(listingId, userId, photoId, command(id));
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger calls = new AtomicInteger();
    when(client.edit(any(), anyString(), anyString())).thenAnswer(call -> {
      calls.incrementAndGet();
      entered.countDown();
      assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
      return new PhotoCorrectionClient.CorrectedImage(png());
    });
    try (var workers = Executors.newFixedThreadPool(2)) {
      var first = workers.submit(() -> execution.execute(id));
      assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
      var second = workers.submit(() -> execution.execute(id));
      second.get(10, TimeUnit.SECONDS);
      release.countDown();
      first.get(10, TimeUnit.SECONDS);
    } finally {
      release.countDown();
    }
    assertThat(calls).hasValue(1);
    assertThat(corrections.findById(id).orElseThrow().getStatus()).isEqualTo(CorrectionStatus.ready);
  }

  @Test
  void invalidModelImageFailsAttemptWithoutCreatingArtifactReservation() {
    UUID id = UUID.randomUUID();
    state.start(listingId, userId, photoId, command(id));
    when(client.edit(any(), anyString(), anyString()))
        .thenReturn(new PhotoCorrectionClient.CorrectedImage(new byte[] {1, 2, 3}));

    execution.execute(id);

    assertThat(corrections.findById(id).orElseThrow().getStatus()).isEqualTo(CorrectionStatus.failed);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM photo_correction_artifact WHERE correction_id=?",
        Integer.class, id)).isZero();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM file_cleanup WHERE file_key LIKE ?",
        Integer.class, "correction/" + id + "/%")).isZero();
  }

  @Test
  void lateResultAfterDiscardCannotRestorePreviewAndArtifactIsQueuedForCleanup() {
    UUID id = UUID.randomUUID();
    state.start(listingId, userId, photoId, command(id));
    when(client.edit(any(), anyString(), anyString())).thenAnswer(call -> {
      state.discard(listingId, userId, id, 2);
      return new PhotoCorrectionClient.CorrectedImage(png());
    });
    execution.execute(id);
    assertThat(corrections.findById(id).orElseThrow().getStatus()).isEqualTo(CorrectionStatus.failed);
    assertThat(corrections.findById(id).orElseThrow().getPreviewFileKey()).isNull();
    assertThat(jdbc.queryForObject("SELECT state FROM photo_correction_artifact WHERE correction_id=?",
        String.class, id)).isEqualTo("delete_pending");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM file_cleanup WHERE file_key LIKE ?", Integer.class,
        "correction/" + id + "/%")).isEqualTo(1);
    verify(client).edit(any(), anyString(), anyString());
  }

  @Test
  void lateResultAfterDeadlineIsFailedAndItsStoredArtifactIsDeleted() {
    UUID id = UUID.randomUUID();
    state.start(listingId, userId, photoId, command(id));
    when(client.edit(any(), anyString(), anyString())).thenAnswer(call -> {
      jdbc.update("UPDATE photo_correction SET created_at=clock_timestamp()-interval '2 minutes', "
          + "deadline_at=clock_timestamp()-interval '1 minute' WHERE id=?", id);
      assertThat(state.expireExpired()).isEqualTo(1);
      return new PhotoCorrectionClient.CorrectedImage(png());
    });
    execution.execute(id);
    assertThat(corrections.findById(id).orElseThrow().getErrorCode()).isEqualTo("PHOTO_CORRECTION_TIMEOUT");
    assertThat(jdbc.queryForObject("SELECT state FROM photo_correction_artifact WHERE correction_id=?",
        String.class, id)).isEqualTo("delete_pending");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM file_cleanup WHERE file_key LIKE ?", Integer.class,
        "correction/" + id + "/%")).isEqualTo(1);
  }

  @Test
  void unconfiguredProviderRejectsStartWithoutConsumingIdentifier() {
    UUID id = UUID.randomUUID();
    when(client.isConfigured()).thenReturn(false);
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> execution.start(listingId, userId, photoId, command(id)))
        .isInstanceOfSatisfying(com.adtune.backend.web.ApiProblem.class,
            problem -> assertThat(problem.status()).isEqualTo(503));
    assertThat(corrections.findById(id)).isEmpty();
    assertThat(jdbc.queryForObject("SELECT photo_correction_revision FROM listing WHERE id=?", Long.class, listingId))
        .isZero();
  }

  @Test
  void cleanupSkipsRetainedBytesAndReconcilesAbandonedWritingReservationAfterCrash() {
    UUID retainedId = UUID.randomUUID();
    state.start(listingId, userId, photoId, command(retainedId));
    execution.execute(retainedId);
    String retainedKey = corrections.findById(retainedId).orElseThrow().getPreviewFileKey();
    jdbc.update("INSERT INTO file_cleanup(file_key) VALUES (?)", retainedKey);
    cleanupJob.cleanup();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM file_cleanup WHERE file_key=?", Integer.class, retainedKey))
        .isEqualTo(1);
    verify(storage, never()).delete(retainedKey);

    UUID crashedId = UUID.randomUUID();
    state.discard(listingId, userId, retainedId, 2);
    state.start(listingId, userId, photoId, command(crashedId, 2));
    String abandonedKey = "correction/" + crashedId + "/abandoned.png";
    jdbc.update("INSERT INTO photo_correction_artifact(file_key,correction_id,state,created_at) "
        + "VALUES (?,?,'writing',clock_timestamp()-interval '20 minutes')", abandonedKey, crashedId);
    jdbc.update("UPDATE photo_correction SET created_at=clock_timestamp()-interval '21 minutes', "
        + "deadline_at=clock_timestamp()-interval '20 minutes', execution_started_at=clock_timestamp()-interval '20 minutes' "
        + "WHERE id=?", crashedId);
    assertThat(execution.reconcileStaleArtifacts()).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT state FROM photo_correction_artifact WHERE file_key=?",
        String.class, abandonedKey)).isEqualTo("delete_pending");
    cleanupJob.cleanup();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM photo_correction_artifact WHERE file_key=?",
        Integer.class, abandonedKey)).isZero();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM file_cleanup WHERE file_key=?", Integer.class, abandonedKey))
        .isZero();
    verify(storage).delete(abandonedKey);
  }

  @Test
  void rejectedQueuePersistsFailureAndUncertainStoreFailureSchedulesCleanup() {
    UUID rejected = UUID.randomUUID();
    when(executor.submit(any(Runnable.class))).thenThrow(new java.util.concurrent.RejectedExecutionException("full"));
    execution.start(listingId, userId, photoId, command(rejected));
    assertThat(corrections.findById(rejected).orElseThrow().getStatus()).isEqualTo(CorrectionStatus.failed);

    UUID writeFailure = UUID.randomUUID();
    state.start(listingId, userId, photoId, command(writeFailure, 1, rejected));
    when(storage.store(anyString(), any())).thenThrow(new IllegalStateException("write uncertain"));
    execution.execute(writeFailure);
    assertThat(corrections.findById(writeFailure).orElseThrow().getStatus()).isEqualTo(CorrectionStatus.failed);
    List<String> keys = jdbc.query("SELECT file_key FROM file_cleanup ORDER BY file_key",
        (rs, row) -> rs.getString(1));
    assertThat(keys).anyMatch(key -> key.startsWith("correction/" + writeFailure + "/"));
    assertThat(jdbc.queryForObject("SELECT state FROM photo_correction_artifact WHERE correction_id=?",
        String.class, writeFailure)).isEqualTo("delete_pending");
  }

  @Test
  void authenticatedPreviewReturnsPrivateBytesAndHidesNonOwnerOrMismatchedSource() throws Exception {
    UUID id = UUID.randomUUID();
    state.start(listingId, userId, photoId, command(id));
    String url = "/v1/listings/" + listingId + "/photos/" + photoId + "/corrections/" + id + "/preview";
    mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url)
            .cookie(new Cookie("session", sessionToken)))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict())
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code")
            .value("PHOTO_CORRECTION_NOT_READY"));
    execution.execute(id);
    mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url)
            .cookie(new Cookie("session", sessionToken)))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().contentType("image/png"))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
            .string("Cache-Control", "private, no-store"))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().bytes(png()));

    var outsider = auth.register("corr.other." + UUID.randomUUID().toString().substring(0, 8), "long-password-12");
    mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url)
            .cookie(new Cookie("session", outsider.token())))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound());
    mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
            "/v1/listings/" + listingId + "/photos/" + UUID.randomUUID() + "/corrections/" + id + "/preview")
            .cookie(new Cookie("session", sessionToken)))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound());
  }

  private PhotoCorrectionStateService.StartCommand command(UUID id) {
    return command(id, 0, null);
  }

  private PhotoCorrectionStateService.StartCommand command(UUID id, long revision) {
    return command(id, revision, null);
  }

  private PhotoCorrectionStateService.StartCommand command(UUID id, long revision, UUID retry) {
    return new PhotoCorrectionStateService.StartCommand(2, revision, PhotoImprovement.clutter, id, retry);
  }

  private String listingSnapshot() {
    return jdbc.queryForObject("SELECT (to_jsonb(l)-'photo_correction_id'-'photo_correction_revision')::text "
        + "FROM listing l WHERE id=?", String.class, listingId);
  }

  private static byte[] png() {
    try {
      var image = new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB);
      image.setRGB(0, 0, 0x33AA55);
      var out = new ByteArrayOutputStream();
      ImageIO.write(image, "png", out);
      return out.toByteArray();
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
  }
}
