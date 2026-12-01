package com.adtune.backend.photo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.adtune.backend.ai.AdGenerationClient;
import com.adtune.backend.ai.PhotoAnalysisClient;
import com.adtune.backend.db.AppUser;
import com.adtune.backend.db.ChannelRepository;
import com.adtune.backend.db.PhotoImprovement;
import com.adtune.backend.db.UserRepository;
import com.adtune.backend.generation.GenerationService;
import com.adtune.backend.listing.ListingService;
import com.adtune.backend.photo.correction.CorrectionStatus;
import com.adtune.backend.photo.correction.PhotoCorrection;
import com.adtune.backend.photo.correction.PhotoCorrectionRepository;
import com.adtune.backend.photo.correction.PhotoCorrectionStateService;
import com.adtune.backend.web.ApiProblem;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** Real PostgreSQL tests for durable photo-correction state and shared mutation locking. */
@SpringBootTest(properties = {
    "spring.datasource.url=${DB_TEST_URL}",
    "adtune.ai.openai.api-key=test-key",
    "photo.dir=build/test-photos",
    "adtune.ai-tasks.async=true"})
@EnabledIfEnvironmentVariable(named = "DB_TEST_URL", matches = ".+")
class PhotoCorrectionStateIntegrationTest {

  private static final String INSTRUCTION = "Убрать пустую коробку справа от дивана.";
  private static final String DATA = "{\"deal\":{\"type\":\"sale\",\"price\":1},"
      + "\"object\":{\"type\":\"flat\",\"totalArea\":1,\"roomsCount\":1},"
      + "\"location\":{\"address\":\"Москва\"}}";

  @Autowired private JdbcTemplate jdbc;
  @Autowired private UserRepository users;
  @Autowired private PhotoCorrectionStateService corrections;
  @Autowired private PhotoCorrectionRepository correctionRows;
  @Autowired private ListingService listings;
  @Autowired private PhotoService photos;
  @Autowired private GenerationService generation;
  @Autowired private ChannelRepository channels;
  @MockitoBean private AdGenerationClient adGenerationClient;
  @MockitoBean private PhotoAnalysisClient photoAnalysisClient;
  @MockitoBean(name = "aiExecutor") private ExecutorService aiExecutor;

  private UUID userId;
  private UUID listingId;
  private UUID sourcePhotoId;
  private AppUser owner;

  @BeforeEach
  void seedEligibleSourcePhoto() {
    userId = UUID.randomUUID();
    listingId = UUID.randomUUID();
    sourcePhotoId = UUID.randomUUID();
    String login = "corr." + UUID.randomUUID().toString().substring(0, 8);
    jdbc.update("INSERT INTO users(id, login, password_hash) VALUES (?, ?, 'test-hash')", userId, login);
    jdbc.update("INSERT INTO listing(id, user_id, version, status, data) VALUES (?, ?, 2, 'draft', ?::jsonb)",
        listingId, userId, DATA);
    jdbc.update("""
        INSERT INTO photo(id, listing_id, s3_key, thumbnail_s3_key, file_name, mime_type, size_bytes,
          status, quality, quality_reason, scene, improvement_type, edit_instruction)
        VALUES (?, ?, ?, ?, 'room.png', 'image/png', 123, 'ready', 'good', 'Резкий кадр', 'Гостиная',
          'clutter', ?)
        """, sourcePhotoId, listingId, "test/" + sourcePhotoId + ".png",
        "test/" + sourcePhotoId + "-thumb.jpg", INSTRUCTION);
    owner = users.findById(userId).orElseThrow();
  }

  @AfterEach
  void removeFixture() {
    if (userId != null) jdbc.update("DELETE FROM users WHERE id = ?", userId);
  }

  @Test
  void startSnapshotsServerInstructionAndClientIdsAreNeverReused() {
    UUID id = UUID.randomUUID();
    PhotoCorrection created = corrections.start(listingId, userId, sourcePhotoId, command(2, 0, id, null));

    assertThat(created.getId()).isEqualTo(id);
    assertThat(created.getSourcePhotoId()).isEqualTo(sourcePhotoId);
    assertThat(created.getInstruction()).isEqualTo(INSTRUCTION);
    assertThat(created.getStatus()).isEqualTo(CorrectionStatus.processing);
    assertThat(created.getDeadlineAt()).isAfter(created.getCreatedAt());
    assertThat(currentId()).isEqualTo(id);
    assertThat(revision()).isEqualTo(1L);
    assertThatThrownBy(() -> corrections.start(listingId, userId, sourcePhotoId,
        command(2, 1, UUID.randomUUID(), null)))
        .isInstanceOfSatisfying(ApiProblem.class, error -> assertThat(error.code()).isEqualTo("PHOTO_CORRECTION_ACTIVE"));

    assertThatThrownBy(() -> corrections.start(listingId, UUID.randomUUID(), sourcePhotoId,
        command(2, 1, UUID.randomUUID(), null)))
        .isInstanceOfSatisfying(ApiProblem.class, error -> assertThat(error.status()).isEqualTo(404));
  }

  @Test
  void startRejectsSourcesWithoutAnOfferedImprovement() {
    UUID noOffer = UUID.randomUUID();
    insertEligiblePhoto(noOffer, false);
    assertProblem("PHOTO_CORRECTION_NOT_OFFERED", () -> corrections.start(listingId, userId,
        noOffer, command(2, 0, UUID.randomUUID(), null)));
    assertProblem("NOT_FOUND", () -> corrections.start(listingId, userId,
        UUID.randomUUID(), command(2, 0, UUID.randomUUID(), null)));
    assertThat(currentId()).isNull();
    assertThat(revision()).isZero();
    assertThat(correctionRows.findHistory(listingId)).isEmpty();
  }

  @Test
  void failedAttemptAllowsMutationsRetryKeepsSnapshotAndDiscardClearsPointer() throws Exception {
    UUID firstId = UUID.randomUUID();
    PhotoCorrection first = corrections.start(listingId, userId, sourcePhotoId, command(2, 0, firstId, null));
    jdbc.update("UPDATE photo SET edit_instruction = 'Позднее изменение исходной подсказки' WHERE id = ?",
        sourcePhotoId);
    assertThat(correctionRows.findById(firstId).orElseThrow().getInstruction()).isEqualTo(INSTRUCTION);
    assertThat(corrections.failCurrent(listingId, firstId, "PROVIDER_FAILED", "temporary failure")).isTrue();
    assertThat(corrections.failCurrent(listingId, firstId, "LATE_RESULT", "must be ignored")).isFalse();
    assertThat(correctionRows.findById(firstId).orElseThrow().getStatus()).isEqualTo(CorrectionStatus.failed);
    assertThat(revision()).isEqualTo(1L); // background transition does not change the revision

    listings.update(owner, listingId, JsonMapper.builder().build().readTree(DATA), 2);
    assertThat(jdbc.queryForObject("SELECT version FROM listing WHERE id = ?", Integer.class, listingId)).isEqualTo(3);
    assertThat(currentId()).isEqualTo(firstId); // ordinary edit preserves the retryable failed pointer

    UUID retryId = UUID.randomUUID();
    PhotoCorrection retry = corrections.start(listingId, userId, sourcePhotoId,
        command(3, 1, retryId, firstId));
    assertThat(retry.getSourcePhotoId()).isEqualTo(first.getSourcePhotoId());
    assertThat(retry.getInstruction()).isEqualTo("Позднее изменение исходной подсказки");
    assertThat(revision()).isEqualTo(2L);
    assertThatThrownBy(() -> corrections.start(listingId, userId, sourcePhotoId,
        command(3, 2, UUID.randomUUID(), null)))
        .isInstanceOfSatisfying(ApiProblem.class, error -> assertThat(error.code()).isEqualTo("PHOTO_CORRECTION_ACTIVE"));

    corrections.discard(listingId, userId, retryId, 3);
    assertThat(currentId()).isNull();
    assertThat(revision()).isEqualTo(3L);
    assertThat(correctionRows.findHistory(listingId)).extracting(PhotoCorrection::getId)
        .containsExactly(firstId, retryId);
    assertThatThrownBy(() -> corrections.start(listingId, userId, sourcePhotoId,
        command(3, 3, firstId, null)))
        .isInstanceOfSatisfying(ApiProblem.class, error -> assertThat(error.code()).isEqualTo("PHOTO_CORRECTION_DUPLICATE"));
  }

  @Test
  void processingAndReadyBlockAllContentMutationsWithoutPartialWrites() {
    UUID processingId = UUID.randomUUID();
    corrections.start(listingId, userId, sourcePhotoId, command(2, 0, processingId, null));
    assertMutationsBlockedAtVersion(2);
    assertThat(jdbc.queryForObject("SELECT version FROM listing WHERE id = ?", Integer.class, listingId)).isEqualTo(2);
    assertThat(photos.viewsOf(listingId)).hasSize(1);

    corrections.discard(listingId, userId, processingId, 2);
    UUID readyId = UUID.randomUUID();
    corrections.start(listingId, userId, sourcePhotoId, command(2, 2, readyId, null));
    jdbc.update("""
        UPDATE photo_correction SET status = 'ready', completed_at = clock_timestamp(),
          preview_file_key = ?, preview_mime_type = 'image/png', preview_size_bytes = 321
        WHERE id = ?
        """, "test/" + readyId + "-preview.png", readyId);
    assertMutationsBlockedAtVersion(2);
    assertThat(revision()).isEqualTo(3L);
    assertThat(currentId()).isEqualTo(readyId);
    corrections.discard(listingId, userId, readyId, 2);
    assertThat(currentId()).isNull();
    assertThat(revision()).isEqualTo(4L);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM file_cleanup WHERE file_key = ?", Integer.class,
        "test/" + readyId + "-preview.png")).isEqualTo(1);
  }

  @Test
  void expirationFailsOnlyCurrentAttemptAndLateBackgroundResultCannotReviveIt() {
    UUID id = UUID.randomUUID();
    corrections.start(listingId, userId, sourcePhotoId, command(2, 0, id, null));
    jdbc.update("UPDATE photo_correction SET created_at = clock_timestamp() - interval '6 minutes', "
        + "deadline_at = clock_timestamp() - interval '1 second' WHERE id = ?", id);

    assertThat(corrections.expireExpired()).isEqualTo(1);
    PhotoCorrection expired = correctionRows.findById(id).orElseThrow();
    assertThat(expired.getStatus()).isEqualTo(CorrectionStatus.failed);
    assertThat(expired.getErrorCode()).isEqualTo("PHOTO_CORRECTION_TIMEOUT");
    assertThat(corrections.failCurrent(listingId, id, "LATE_RESULT", "ignored")).isFalse();
    assertThat(revision()).isEqualTo(1L);
  }

  @Test
  void correctionLifecyclePreservesListingBusinessFieldsAndTimestamps() {
    jdbc.update("UPDATE listing SET status = 'ready', result = ?::jsonb, updated_at = ? WHERE id = ?",
        "{\"kept\":\"old result\"}", java.time.OffsetDateTime.parse("2026-11-20T11:12:13Z"), listingId);
    String before = listingBusinessSnapshot();

    UUID firstId = UUID.randomUUID();
    corrections.start(listingId, userId, sourcePhotoId, command(2, 0, firstId, null));
    corrections.failCurrent(listingId, firstId, "PROVIDER_FAILED", "failure");
    UUID retryId = UUID.randomUUID();
    corrections.start(listingId, userId, sourcePhotoId, command(2, 1, retryId, firstId));
    corrections.discard(listingId, userId, retryId, 2);
    UUID expiringId = UUID.randomUUID();
    corrections.start(listingId, userId, sourcePhotoId, command(2, 3, expiringId, null));
    jdbc.update("UPDATE photo_correction SET created_at = clock_timestamp() - interval '6 minutes', "
        + "deadline_at = clock_timestamp() - interval '1 second' WHERE id = ?", expiringId);
    assertThat(corrections.expireExpired()).isEqualTo(1);

    assertThat(listingBusinessSnapshot()).isEqualTo(before);
    assertThat(revision()).isEqualTo(4L);
    assertThat(correctionRows.findHistory(listingId)).hasSize(3);
  }

  @Test
  void failedSourceRemovalClearsCurrentPointerButRetainsAttemptHistory() {
    UUID id = UUID.randomUUID();
    UUID otherPhotoId = UUID.randomUUID();
    insertEligiblePhoto(otherPhotoId, false);
    corrections.start(listingId, userId, sourcePhotoId, command(2, 0, id, null));
    corrections.failCurrent(listingId, id, "PROVIDER_FAILED", "failure");

    assertThat(photos.remove(owner, listingId, otherPhotoId, 2)).isEqualTo(3);
    assertThat(currentId()).isEqualTo(id);
    assertThat(revision()).isEqualTo(1L);
    assertThat(photos.remove(owner, listingId, sourcePhotoId, 3)).isEqualTo(4);
    assertThat(currentId()).isNull();
    assertThat(revision()).isEqualTo(2L);
    assertThat(correctionRows.findByIdAndListingId(id, listingId)).isPresent();
    assertThat(correctionRows.findByIdAndListingId(id, listingId).orElseThrow().getSourcePhotoId())
        .isEqualTo(sourcePhotoId);
  }

  @Test
  void optimisticRevisionVersionAndRetrySourceAreValidated() {
    assertProblem("VERSION_CONFLICT", () -> corrections.start(listingId, userId, sourcePhotoId,
        command(1, 0, UUID.randomUUID(), null)));
    assertProblem("PHOTO_CORRECTION_CHANGED", () -> corrections.start(listingId, userId, sourcePhotoId,
        command(2, 9, UUID.randomUUID(), null)));
    UUID firstId = UUID.randomUUID();
    corrections.start(listingId, userId, sourcePhotoId, command(2, 0, firstId, null));
    corrections.failCurrent(listingId, firstId, "FAILED", "failed");
    UUID anotherSource = UUID.randomUUID();
    insertEligiblePhoto(anotherSource, true);
    assertProblem("VERSION_CONFLICT", () -> corrections.start(listingId, userId, sourcePhotoId,
        command(1, 1, UUID.randomUUID(), firstId)));
    assertProblem("PHOTO_CORRECTION_CHANGED", () -> corrections.start(listingId, userId, anotherSource,
        command(2, 1, UUID.randomUUID(), firstId)));
    assertThat(revision()).isEqualTo(1L);
    assertThat(correctionRows.findHistory(listingId)).hasSize(1);
  }

  @Test
  void databaseRejectsFailedRowsWithoutErrorsAndReadyRowsWithPartialPreview() {
    UUID id = UUID.randomUUID();
    corrections.start(listingId, userId, sourcePhotoId, command(2, 0, id, null));
    assertThatThrownBy(() -> jdbc.update("UPDATE photo_correction SET status = 'failed', "
        + "completed_at = clock_timestamp() WHERE id = ?", id))
        .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    assertThatThrownBy(() -> jdbc.update("UPDATE photo_correction SET status = 'ready', "
        + "completed_at = clock_timestamp(), preview_file_key = 'partial.png' WHERE id = ?", id))
        .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    assertThat(correctionRows.findById(id).orElseThrow().getStatus()).isEqualTo(CorrectionStatus.processing);
  }

  @Test
  void correctionStartAndListingEditSerializeOnListingRow() throws Exception {
    CyclicBarrier startTogether = new CyclicBarrier(2);
    UUID correctionId = UUID.randomUUID();
    try (var pool = Executors.newFixedThreadPool(2)) {
      var start = pool.submit(() -> {
        startTogether.await(10, TimeUnit.SECONDS);
        try {
          corrections.start(listingId, userId, sourcePhotoId, command(2, 0, correctionId, null));
          return "started";
        } catch (ApiProblem problem) {
          return problem.code();
        }
      });
      var edit = pool.submit(() -> {
        startTogether.await(10, TimeUnit.SECONDS);
        try {
          listings.update(owner, listingId, JsonMapper.builder().build().readTree(DATA), 2);
          return "edited";
        } catch (ApiProblem problem) {
          return problem.code();
        }
      });
      String startOutcome = start.get(20, TimeUnit.SECONDS);
      String editOutcome = edit.get(20, TimeUnit.SECONDS);
      assertThat((startOutcome.equals("started") && editOutcome.equals("PHOTO_CORRECTION_ACTIVE"))
          || (editOutcome.equals("edited") && startOutcome.equals("VERSION_CONFLICT"))).isTrue();
    }
    // Both cannot win: the serialized operation leaves either a new attempt or the incremented listing version.
    assertThat(currentId() == null || currentId().equals(correctionId)).isTrue();
    assertThat(jdbc.queryForObject("SELECT version FROM listing WHERE id = ?", Integer.class, listingId))
        .isBetween(2, 3);
  }

  @Test
  void correctionStartAndGenerationSerializeAndPreventBothFromStarting() throws Exception {
    UUID correctionId = UUID.randomUUID();
    UUID channelId = channels.findByIsActiveTrueOrderByName().get(0).getId();
    CyclicBarrier startTogether = new CyclicBarrier(2);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var correction = pool.submit(() -> {
        startTogether.await(10, TimeUnit.SECONDS);
        try {
          corrections.start(listingId, userId, sourcePhotoId, command(2, 0, correctionId, null));
          return "correction-started";
        } catch (ApiProblem problem) {
          return problem.code();
        }
      });
      var generating = pool.submit(() -> {
        startTogether.await(10, TimeUnit.SECONDS);
        try {
          generation.start(owner, listingId, 2, List.of(channelId));
          return "generation-started";
        } catch (ApiProblem problem) {
          return problem.code();
        }
      });
      String correctionOutcome = correction.get(20, TimeUnit.SECONDS);
      String generationOutcome = generating.get(20, TimeUnit.SECONDS);
      assertThat(correctionOutcome.equals("correction-started")
          && generationOutcome.equals("PHOTO_CORRECTION_ACTIVE")
          || generationOutcome.equals("generation-started")
          && correctionOutcome.equals("LISTING_BUSY")).isTrue();
      if (generationOutcome.equals("generation-started")) {
        assertThat(currentId()).isNull();
        assertThat(jdbc.queryForObject("SELECT status::text FROM listing WHERE id = ?", String.class, listingId))
            .isEqualTo("generating");
      } else {
        assertThat(currentId()).isEqualTo(correctionId);
        assertThat(jdbc.queryForObject("SELECT status::text FROM listing WHERE id = ?", String.class, listingId))
            .isEqualTo("draft");
      }
    }
  }

  private void assertMutationsBlockedAtVersion(int version) {
    assertProblem("PHOTO_CORRECTION_ACTIVE", () -> listings.update(owner, listingId,
        JsonMapper.builder().build().createObjectNode(), version));
    assertProblem("PHOTO_CORRECTION_ACTIVE", () -> listings.delete(owner, listingId, version));
    assertProblem("PHOTO_CORRECTION_ACTIVE", () -> photos.upload(owner, listingId, null, version));
    assertProblem("PHOTO_CORRECTION_ACTIVE", () -> photos.remove(owner, listingId, sourcePhotoId, version));
    assertProblem("PHOTO_CORRECTION_ACTIVE", () -> generation.start(owner, listingId, version, List.of()));
  }

  private static void assertProblem(String code, org.assertj.core.api.ThrowableAssert.ThrowingCallable operation) {
    assertThatThrownBy(operation).isInstanceOfSatisfying(ApiProblem.class,
        error -> assertThat(error.code()).isEqualTo(code));
  }

  private PhotoCorrectionStateService.StartCommand command(int version, long revision,
      UUID correctionId, UUID retryId) {
    return new PhotoCorrectionStateService.StartCommand(version, revision,
        PhotoImprovement.clutter, correctionId, retryId);
  }

  private void insertEligiblePhoto(UUID photoId, boolean eligible) {
    jdbc.update("""
        INSERT INTO photo(id, listing_id, s3_key, thumbnail_s3_key, file_name, mime_type, size_bytes,
          status, quality, quality_reason, scene, improvement_type, edit_instruction)
        VALUES (?, ?, ?, ?, 'extra.png', 'image/png', 99, 'ready', 'good', 'Резкий кадр', 'Гостиная',
          CAST(? AS photo_improvement), ?)
        """, photoId, listingId, "test/" + photoId + ".png", "test/" + photoId + "-thumb.jpg",
        eligible ? "clutter" : null, eligible ? "Убрать лишний предмет." : null);
  }

  private UUID currentId() {
    return jdbc.queryForObject("SELECT photo_correction_id FROM listing WHERE id = ?", UUID.class, listingId);
  }

  private long revision() {
    return jdbc.queryForObject("SELECT photo_correction_revision FROM listing WHERE id = ?", Long.class, listingId);
  }

  private String listingBusinessSnapshot() {
    return jdbc.queryForObject("""
        SELECT (to_jsonb(l) - 'photo_correction_id' - 'photo_correction_revision')::text
        FROM listing l WHERE id = ?
        """, String.class, listingId);
  }
}
