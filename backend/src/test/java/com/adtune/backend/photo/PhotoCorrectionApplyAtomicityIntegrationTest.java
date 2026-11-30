package com.adtune.backend.photo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

import com.adtune.backend.ai.PhotoAnalysisClient;
import com.adtune.backend.ai.PhotoCorrectionClient;
import com.adtune.backend.db.AppUser;
import com.adtune.backend.db.PhotoImprovement;
import com.adtune.backend.db.UserRepository;
import com.adtune.backend.photo.correction.PhotoCorrectionApplyService;
import com.adtune.backend.photo.correction.PhotoCorrectionStateService;
import com.adtune.backend.support.IsolatedPostgres;
import com.adtune.backend.web.ApiProblem;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** Committed PostgreSQL and real files; only analysis and its executor are substituted. */
@SpringBootTest(properties = "adtune.ai-tasks.async=true")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@EnabledIfEnvironmentVariable(named = "DB_TEST_URL", matches = ".+")
class PhotoCorrectionApplyAtomicityIntegrationTest {
  private static final IsolatedPostgres DATABASE = new IsolatedPostgres();
  private static final Path DIRECTORY = Path.of("build/test-photos/atomic-" + UUID.randomUUID()).toAbsolutePath();
  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", DATABASE::url);
    registry.add("photo.dir", DIRECTORY::toString);
  }
  @AfterAll static void closeDatabase() throws Exception { DATABASE.close(); }
  @Autowired JdbcTemplate jdbc;
  @Autowired UserRepository users;
  @Autowired PhotoCorrectionApplyService apply;
  @Autowired PhotoCorrectionStateService state;
  @Autowired FileCleanupJob cleanup;
  @Autowired PhotoService photos;
  @MockitoSpyBean PhotoStorage storage;
  @MockitoSpyBean org.springframework.transaction.PlatformTransactionManager transactionManager;
  @MockitoBean PhotoCorrectionClient client;
  @MockitoBean PhotoAnalysisClient analysis;
  @MockitoBean(name = "aiExecutor") ExecutorService aiExecutor;
  private AppUser owner;
  private UUID listing;
  private UUID source;
  private UUID correction;
  private String previewKey;
  private List<UUID> originalOrder;

  @BeforeEach
  void seedFullGalleryAndReadyCorrection() {
    owner = users.save(AppUser.register("atomic." + UUID.randomUUID().toString().substring(0, 8), "hash"));
    listing = UUID.randomUUID();
    correction = UUID.randomUUID();
    jdbc.update("INSERT INTO listing(id,user_id,version,status,data,result) VALUES (?, ?, 5, 'ready', '{}'::jsonb, '{\"channels\":[]}'::jsonb)", listing, owner.getId());
    for (int position = 0; position < 20; position++) {
      UUID photo = UUID.randomUUID();
      jdbc.update("""
          INSERT INTO photo(id,listing_id,sort_order,s3_key,thumbnail_s3_key,file_name,mime_type,
            size_bytes,status,quality,quality_reason,scene,improvement_type,edit_instruction)
          VALUES (?,?,?,?,?,'room.png','image/png',42,'ready','good','Резкий кадр','Комната','clutter','Убрать коробку')
          """, photo, listing, position, "source/" + photo + ".png", "source/" + photo + "-thumb.jpg");
      if (position == 10) source = photo;
    }
    storage.store("source/" + source + ".png", png(30));
    storage.store("source/" + source + "-thumb.jpg", png(30));
    previewKey = "correction/" + correction + "/preview.png";
    storage.store(previewKey, png(90));
    jdbc.update("""
        INSERT INTO photo_correction(id,listing_id,source_photo_id,improvement_type,instruction,status,
          created_at,deadline_at,completed_at,preview_file_key,preview_mime_type,preview_size_bytes)
        VALUES (?,?,?,'clutter','Убрать коробку','ready',clock_timestamp()-interval '1 minute',
          clock_timestamp()+interval '4 minutes',clock_timestamp(),?,'image/png',?)
        """, correction, listing, source, previewKey, png(90).length);
    jdbc.update("INSERT INTO photo_correction_artifact(file_key,correction_id,state) VALUES (?,?,'retained')", previewKey, correction);
    jdbc.update("UPDATE listing SET photo_correction_id=?,photo_correction_revision=1 WHERE id=?", correction, listing);
    originalOrder = activeIds();
    when(client.isConfigured()).thenReturn(false); // Existing results remain resolvable after provider removal.
  }

  @Test
  void replacementKeepsAllTwentySlotsAndCleanupCannotDeleteAppliedFiles() {
    var result = apply.apply(owner, listing, source, correction, 5);
    List<UUID> current = activeIds();
    assertThat(current).hasSize(20);
    for (int index = 0; index < 20; index++) {
      if (index == 10) assertThat(current.get(index)).isNotEqualTo(source);
      else assertThat(current.get(index)).isEqualTo(originalOrder.get(index));
    }
    assertThat(result.version()).isEqualTo(6);
    assertThat(result.status()).isEqualTo("draft");
    assertThat(result.result().path("channels").isArray()).isTrue();
    assertThat(result.photoCorrectionRevision()).isEqualTo(2L);
    assertThat(result.photoCorrection()).isNull();
    UUID installed = current.get(10);
    String key = jdbc.queryForObject("SELECT s3_key FROM photo WHERE id=?", String.class, installed);
    String thumbnail = jdbc.queryForObject("SELECT thumbnail_s3_key FROM photo WHERE id=?", String.class, installed);
    cleanup.cleanup();
    assertThat(storage.load(key)).isEqualTo(png(90));
    assertThat(storage.load(thumbnail)).isNotEmpty();
    assertThat(photos.content(owner, listing, source, false).bytes()).isEqualTo(png(30));
    assertThat(jdbc.queryForObject("SELECT count(*) FROM photo_correction_artifact WHERE file_key IN (?,?)", Integer.class, key, thumbnail)).isZero();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM file_cleanup WHERE file_key IN (?,?)", Integer.class, key, thumbnail)).isZero();
    photos.remove(owner, listing, installed, 6);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM photo WHERE id IN (?,?)", Integer.class, source, installed)).isZero();
    cleanup.cleanup();
    assertThat(java.nio.file.Files.exists(DIRECTORY.resolve("source/" + source + ".png"))).isFalse();
    assertThat(java.nio.file.Files.exists(DIRECTORY.resolve(key))).isFalse();
  }

  @Test
  void partialStoreFailureDoesNotArchiveSourceOrLoseCurrentPreview() {
    var staged = new CopyOnWriteArrayList<String>();
    doAnswer(invocation -> {
      String key = invocation.getArgument(0);
      staged.add(key);
      if (key.startsWith("thumb/")) throw new IllegalStateException("simulated uncertain write");
      return invocation.callRealMethod();
    }).when(storage).store(anyString(), any(byte[].class));
    assertThatThrownBy(() -> apply.apply(owner, listing, source, correction, 5)).isInstanceOf(RuntimeException.class);
    assertThat(activeIds()).isEqualTo(originalOrder);
    assertThat(jdbc.queryForObject("SELECT version FROM listing WHERE id=?", Integer.class, listing)).isEqualTo(5);
    assertThat(jdbc.queryForObject("SELECT photo_correction_id FROM listing WHERE id=?", UUID.class, listing)).isEqualTo(correction);
    assertThat(jdbc.queryForObject("SELECT status FROM photo_correction WHERE id=?", String.class, correction)).isEqualTo("ready");
    cleanup.cleanup();
    for (String key : staged) assertThat(java.nio.file.Files.exists(DIRECTORY.resolve(key))).isFalse();
    assertThat(storage.load(previewKey)).isEqualTo(png(90));
  }

  @Test
  void replacingAttemptDuringFilePreparationCannotApplyOldBytesToNewAttempt() {
    UUID next = UUID.randomUUID();
    AtomicBoolean replaceOnce = new AtomicBoolean();
    doAnswer(invocation -> {
      Object result = invocation.callRealMethod();
      if (replaceOnce.compareAndSet(false, true)) {
        state.discard(listing, owner.getId(), correction, 5);
        state.start(listing, owner.getId(), source, new PhotoCorrectionStateService.StartCommand(
            5, 2, PhotoImprovement.clutter, next, null));
        jdbc.update("""
            UPDATE photo_correction SET status='ready',completed_at=clock_timestamp(),
              preview_file_key=?,preview_mime_type='image/png',preview_size_bytes=? WHERE id=?
            """, "new-preview/" + next, png(100).length, next);
        storage.store("new-preview/" + next, png(100));
        jdbc.update("INSERT INTO photo_correction_artifact(file_key,correction_id,state) VALUES (?,?,'retained')", "new-preview/" + next, next);
      }
      return result;
    }).when(storage).store(anyString(), any(byte[].class));
    assertThatThrownBy(() -> apply.apply(owner, listing, source, correction, 5))
        .isInstanceOfSatisfying(ApiProblem.class, e -> assertThat(e.code()).isEqualTo("PHOTO_CORRECTION_CHANGED"));
    assertThat(activeIds()).isEqualTo(originalOrder);
    assertThat(jdbc.queryForObject("SELECT photo_correction_id FROM listing WHERE id=?", UUID.class, listing)).isEqualTo(next);
    assertThat(jdbc.queryForObject("SELECT status FROM photo_correction WHERE id=?", String.class, next)).isEqualTo("ready");
    assertThat(jdbc.queryForObject("SELECT version FROM listing WHERE id=?", Integer.class, listing)).isEqualTo(5);
    assertThat(storage.load("new-preview/" + next)).isEqualTo(png(100));
  }

  @Test
  void twoConcurrentAppliesInstallExactlyOneReplacementAndReturnConflictForTheOther() throws Exception {
    CyclicBarrier prepared = new CyclicBarrier(2);
    doAnswer(invocation -> {
      Object result = invocation.callRealMethod();
      if (((String) invocation.getArgument(0)).startsWith("thumb/")) prepared.await(10, TimeUnit.SECONDS);
      return result;
    }).when(storage).store(anyString(), any(byte[].class));
    try (var workers = Executors.newFixedThreadPool(2)) {
      var first = workers.submit(this::applyOutcome);
      var second = workers.submit(this::applyOutcome);
      assertThat(List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder("applied", "VERSION_CONFLICT");
    }
    assertThat(activeIds()).hasSize(20);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM photo WHERE listing_id=? AND archive_for_id IS NOT NULL", Integer.class, listing)).isEqualTo(1);
    UUID installed = activeIds().get(10);
    String key = jdbc.queryForObject("SELECT s3_key FROM photo WHERE id=?", String.class, installed);
    cleanup.cleanup();
    assertThat(storage.load(key)).isEqualTo(png(90));
  }

  private String applyOutcome() {
    try { apply.apply(owner, listing, source, correction, 5); return "applied"; }
    catch (ApiProblem e) { return e.code(); }
  }

  @Test
  void lostCommitAcknowledgementCannotScheduleInstalledFilesForDeletion() {
    var committed = new java.util.concurrent.atomic.AtomicInteger();
    doAnswer(invocation -> {
      org.springframework.transaction.TransactionStatus status = invocation.getArgument(0);
      Object result = invocation.callRealMethod();
      if (status.isNewTransaction() && committed.incrementAndGet() == 2) {
        // Snapshot commits first; the second real transaction has installed the replacement.
        throw new org.springframework.transaction.TransactionSystemException("simulated lost commit acknowledgement");
      }
      return result;
    }).when(transactionManager).commit(any(org.springframework.transaction.TransactionStatus.class));
    assertThatThrownBy(() -> apply.apply(owner, listing, source, correction, 5)).isInstanceOf(RuntimeException.class);
    assertThat(committed.get()).isGreaterThanOrEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT version FROM listing WHERE id=?", Integer.class, listing)).isEqualTo(6);
    UUID installed = activeIds().get(10);
    assertThat(installed).isNotEqualTo(source);
    String key = jdbc.queryForObject("SELECT s3_key FROM photo WHERE id=?", String.class, installed);
    String thumbnail = jdbc.queryForObject("SELECT thumbnail_s3_key FROM photo WHERE id=?", String.class, installed);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM file_cleanup WHERE file_key IN (?,?)", Integer.class, key, thumbnail)).isZero();
    cleanup.cleanup();
    assertThat(storage.load(key)).isEqualTo(png(90));
    assertThat(storage.load(thumbnail)).isNotEmpty();
  }
  private List<UUID> activeIds() {
    return jdbc.queryForList("SELECT id FROM photo WHERE listing_id=? AND archive_for_id IS NULL ORDER BY sort_order,id", UUID.class, listing);
  }
  private static byte[] png(int value) {
    try {
      var image = new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB);
      for (int y=0;y<4;y++) for (int x=0;x<4;x++) image.setRGB(x,y,(value<<16)|(value<<8)|value);
      var output = new ByteArrayOutputStream();
      ImageIO.write(image, "png", output);
      return output.toByteArray();
    } catch (java.io.IOException e) { throw new IllegalStateException(e); }
  }
}
