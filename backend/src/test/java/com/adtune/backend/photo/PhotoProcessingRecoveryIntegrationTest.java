package com.adtune.backend.photo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.adtune.backend.ai.PhotoAnalysisClient;
import com.adtune.backend.ai.PhotoAnalysisClient.PhotoAnalysis;
import com.adtune.backend.db.AppUser;
import com.adtune.backend.db.Listing;
import com.adtune.backend.db.ListingRepository;
import com.adtune.backend.db.Photo;
import com.adtune.backend.db.PhotoQuality;
import com.adtune.backend.db.PhotoRepository;
import com.adtune.backend.db.PhotoStatus;
import com.adtune.backend.db.UserRepository;
import com.adtune.backend.support.IsolatedPostgres;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Committed real-PG transitions; no timers, network model requests or test-wide transaction. */
@SpringBootTest(properties = {"adtune.ai-tasks.async=true", "photo.analysis-timeout=1m"})
@EnabledIfEnvironmentVariable(named = "DB_TEST_URL", matches = ".+")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PhotoProcessingRecoveryIntegrationTest {

  private static final IsolatedPostgres DATABASE = new IsolatedPostgres();
  private static final PhotoAnalysis ANALYSIS = new PhotoAnalysis(3, "Хорошая резкость", "Кухня", "Кухня с окном", List.of());

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) {
    properties.add("spring.datasource.url", DATABASE::url);
  }

  @AfterAll
  static void dropDatabase() throws Exception { DATABASE.close(); }

  @Autowired PhotoService service;
  @Autowired PhotoRepository photos;
  @Autowired UserRepository users;
  @Autowired ListingRepository listings;
  @Autowired JdbcTemplate jdbc;
  @Autowired PlatformTransactionManager transactions;
  @Autowired ConfigurableApplicationContext context;
  @MockitoBean PhotoStorage storage;
  @MockitoBean PhotoAnalysisClient model;
  @MockitoBean(answers = org.mockito.Answers.CALLS_REAL_METHODS) TaskScheduler scheduler;
  @MockitoBean(name = "aiExecutor") ExecutorService aiExecutor;

  private AppUser user;
  private Listing listing;

  @BeforeEach
  void setup() {
    jdbc.update("DELETE FROM users");
    jdbc.update("DELETE FROM file_cleanup");
    user = users.save(AppUser.register("recovery." + UUID.randomUUID().toString().substring(0, 8), "hash"));
    listing = listings.save(Listing.newDraft(user.getId(), new ObjectMapper().createObjectNode()));
    listing.markPersisted();
    when(storage.load(anyString())).thenReturn(new byte[] {1, 2, 3});
    when(storage.store(anyString(), any())).thenAnswer(call -> call.getArgument(0));
    when(model.analyze(any(), anyString())).thenReturn(ANALYSIS);
    when(aiExecutor.submit(any(Runnable.class))).thenReturn(CompletableFuture.completedFuture(null));
  }

  @Test
  void sweepExpiresOnlyOldProcessingAndKeepsListingVersionAndReadyResult() {
    Photo stale = photo();
    Photo fresh = photo();
    Photo ready = photo();
    ready.markReady(ready.getThumbnailS3Key(), PhotoQuality.good, "Чётко", "Кухня", "Описание", null, null);
    photos.save(ready);
    expire(stale);
    expire(ready);
    listing.markReady(new ObjectMapper().createObjectNode().put("score", 91));
    listings.save(listing);

    service.sweepExpired();

    assertThat(load(stale).getStatus()).isEqualTo(PhotoStatus.failed);
    assertThat(load(stale).getError()).isNotBlank();
    assertThat(load(fresh).getStatus()).isEqualTo(PhotoStatus.processing);
    assertThat(load(ready).getStatus()).isEqualTo(PhotoStatus.ready);
    assertThat(load(ready).getDescription()).isEqualTo("Описание");
    Listing after = listings.findById(listing.getId()).orElseThrow();
    assertThat(after.getVersion()).isEqualTo(1);
    assertThat(after.getResult().path("score").asInt()).isEqualTo(91);
    verify(model, never()).analyze(any(), anyString());
  }

  @Test
  void newServiceInstanceRecoversCommittedWorkLeftByPreviousProcess() {
    Photo stale = photo();
    expire(stale);
    PhotoService restarted = context.getAutowireCapableBeanFactory().createBean(PhotoService.class);

    restarted.sweepExpired();
    restarted.sweepExpired();

    assertThat(load(stale).getStatus()).isEqualTo(PhotoStatus.failed);
    assertThat(load(stale).getError()).isNotBlank();
    verify(model, never()).analyze(any(), anyString());
  }

  @Test
  void storageRuntimeFailureIsPersistedAsFailed() {
    Photo photo = photo();
    when(storage.load(photo.getS3Key())).thenThrow(new UncheckedIOException(new IOException("disk unavailable")));

    assertThatCode(() -> service.analyze(photo.getId())).doesNotThrowAnyException();

    assertThat(load(photo).getStatus()).isEqualTo(PhotoStatus.failed);
    assertThat(load(photo).getError()).isNotBlank();
    verify(model, never()).analyze(any(), anyString());
  }

  @Test
  void unexpectedModelRuntimeFailureIsPersistedAsFailed() {
    Photo photo = photo();
    when(model.analyze(any(), anyString())).thenThrow(new IllegalStateException("unexpected provider failure"));

    assertThatCode(() -> service.analyze(photo.getId())).doesNotThrowAnyException();

    assertThat(load(photo).getStatus()).isEqualTo(PhotoStatus.failed);
    assertThat(load(photo).getError()).isNotBlank();
  }

  @Test
  void expiredQueuedWorkDoesNotStartStorageOrModelCall() {
    Photo photo = photo();
    expire(photo);

    service.analyze(photo.getId());

    assertThat(load(photo).getStatus()).isEqualTo(PhotoStatus.failed);
    assertThat(load(photo).getError()).isEqualTo(PhotoService.ANALYSIS_TIMEOUT);
    verify(storage, never()).load(anyString());
    verify(model, never()).analyze(any(), anyString());
  }

  @Test
  void terminalReadyAndFailedPhotosAreNeverAnalyzedOrOverwritten() {
    Photo ready = photo();
    ready.markReady(ready.getThumbnailS3Key(), PhotoQuality.good, "Чётко", "Кухня", "Сохранённое описание", null, null);
    photos.save(ready);
    Photo failed = photo();
    failed.markFailed("Ранее сохранённая ошибка");
    photos.save(failed);

    service.analyze(ready.getId());
    service.analyze(failed.getId());

    assertThat(load(ready).getStatus()).isEqualTo(PhotoStatus.ready);
    assertThat(load(ready).getDescription()).isEqualTo("Сохранённое описание");
    assertThat(load(failed).getStatus()).isEqualTo(PhotoStatus.failed);
    assertThat(load(failed).getError()).isEqualTo("Ранее сохранённая ошибка");
    verify(storage, never()).load(anyString());
    verify(model, never()).analyze(any(), anyString());
  }

  @ParameterizedTest(name = "deadline before sweep rejects late failure={0}")
  @ValueSource(booleans = {false, true})
  void completionAfterDeadlineFailsEvenBeforeSweepRuns(boolean fail) {
    Photo photo = photo();
    when(model.analyze(any(), anyString())).thenAnswer(call -> {
      expire(photo);
      if (fail) throw new IllegalStateException("late model error");
      return ANALYSIS;
    });

    service.analyze(photo.getId());

    assertThat(load(photo).getStatus()).isEqualTo(PhotoStatus.failed);
    assertThat(load(photo).getError()).isEqualTo(PhotoService.ANALYSIS_TIMEOUT);
    assertThat(load(photo).getQuality()).isNull();
  }

  @Test
  void executorRejectionAfterRealUploadCommitDoesNotFailUploadOrLeaveProcessing() throws Exception {
    when(aiExecutor.submit(any(Runnable.class))).thenThrow(new RejectedExecutionException("queue full"));
    var image = new java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_RGB);
    var output = new java.io.ByteArrayOutputStream();
    javax.imageio.ImageIO.write(image, "png", output);

    PhotoService.MutationResult uploaded = service.upload(user, listing.getId(),
        new PhotoService.StoredFile(output.toByteArray(), "new.png"), 1);

    assertThat(uploaded.version()).isEqualTo(2);
    Photo persisted = photos.findByListingIdOrderByIdAsc(listing.getId()).getFirst();
    assertThat(persisted.getStatus()).isEqualTo(PhotoStatus.failed);
    assertThat(persisted.getError()).isNotBlank();
    assertThat(listings.findById(listing.getId()).orElseThrow().getVersion()).isEqualTo(2);
    verify(model, never()).analyze(any(), anyString());
  }

  @Test
  void storageAndModelRunOutsideCallerTransactionAndSuccessIsCommitted() {
    Photo photo = photo();
    when(storage.load(anyString())).thenAnswer(call -> {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      return new byte[] {1};
    });
    when(model.analyze(any(), anyString())).thenAnswer(call -> {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      return ANALYSIS;
    });

    new TransactionTemplate(transactions).executeWithoutResult(tx -> service.analyze(photo.getId()));

    assertThat(load(photo).getStatus()).isEqualTo(PhotoStatus.ready);
    assertThat(load(photo).getDescription()).isEqualTo("Кухня с окном");
  }

  @Test
  void deletionWhileAnalysisIsRunningCannotResurrectPhoto() throws Exception {
    Photo photo = photo();
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    when(model.analyze(any(), anyString())).thenAnswer(call -> {
      entered.countDown();
      assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
      return ANALYSIS;
    });
    ExecutorService worker = Executors.newSingleThreadExecutor();
    try {
      var task = worker.submit(() -> service.analyze(photo.getId()));
      assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
      service.remove(user, listing.getId(), photo.getId(), 1);
      release.countDown();
      task.get(10, TimeUnit.SECONDS);
      assertThat(photos.findById(photo.getId())).isEmpty();
      assertThat(jdbc.queryForList("SELECT file_key FROM file_cleanup", String.class))
          .containsExactlyInAnyOrder(photo.getS3Key(), photo.getThumbnailS3Key());
    } finally {
      release.countDown();
      worker.shutdownNow();
      assertThat(worker.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  @ParameterizedTest(name = "timeout rejects late failure={0}")
  @ValueSource(booleans = {false, true})
  void timeoutWinsOverLateSuccessAndFailure(boolean fail) throws Exception {
    Photo photo = photo();
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    when(model.analyze(any(), anyString())).thenAnswer(call -> {
      entered.countDown();
      assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
      if (fail) throw new IllegalStateException("late failure");
      return ANALYSIS;
    });
    ExecutorService worker = Executors.newSingleThreadExecutor();
    try {
      var task = worker.submit(() -> service.analyze(photo.getId()));
      assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
      expire(photo);
      service.sweepExpired();
      String timeoutError = load(photo).getError();
      assertThat(timeoutError).isNotBlank();
      release.countDown();
      task.get(10, TimeUnit.SECONDS);
      assertThat(load(photo).getStatus()).isEqualTo(PhotoStatus.failed);
      assertThat(load(photo).getError()).isEqualTo(timeoutError);
      assertThat(load(photo).getQuality()).isNull();
    } finally {
      release.countDown();
      worker.shutdownNow();
      assertThat(worker.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  private Photo photo() {
    Photo photo = Photo.uploaded(listing.getId(), "orig/" + UUID.randomUUID() + ".png", "flat.png", "image/png", 42);
    photo.attachThumbnail("thumb/" + photo.getId() + ".jpg");
    Photo saved = photos.save(photo);
    saved.markPersisted();
    return saved;
  }

  private void expire(Photo photo) {
    jdbc.update("UPDATE photo SET created_at=clock_timestamp()-interval '1 hour' WHERE id=?", photo.getId());
  }

  private Photo load(Photo photo) { return photos.findById(photo.getId()).orElseThrow(); }
}
