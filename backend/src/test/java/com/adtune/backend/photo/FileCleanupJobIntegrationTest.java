package com.adtune.backend.photo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.adtune.backend.support.IsolatedPostgres;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** Concurrent real transactions against the cleanup queue; all waiting is latch-based. */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "DB_TEST_URL", matches = ".+")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class FileCleanupJobIntegrationTest {

  private static final IsolatedPostgres DATABASE = new IsolatedPostgres();

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) {
    properties.add("spring.datasource.url", DATABASE::url);
  }

  @AfterAll
  static void dropDatabase() throws Exception { DATABASE.close(); }

  @Autowired FileCleanupJob job;
  @Autowired JdbcTemplate jdbc;
  @MockitoBean PhotoStorage storage;
  @MockitoBean(answers = org.mockito.Answers.CALLS_REAL_METHODS) TaskScheduler scheduler;

  @BeforeEach
  void clearQueue() { jdbc.update("DELETE FROM file_cleanup"); }

  @Test
  void failedDeleteStaysQueuedWhileOtherKeysAreDeletedAndNextRunRetriesIt() {
    enqueue("bad");
    enqueue("good");
    doThrow(new UncheckedIOException(new IOException("disk unavailable"))).when(storage).delete("bad");

    job.cleanup();

    assertThat(keys()).containsExactly("bad");
    verify(storage).delete("good");
    doNothing().when(storage).delete("bad");
    job.cleanup();
    assertThat(keys()).isEmpty();
    verify(storage, times(2)).delete("bad");
    verify(storage, times(1)).delete("good");
  }

  @Test
  void keyEnqueuedDuringStorageDeleteIsNotLostByEarlierBatch() throws Exception {
    enqueue("first");
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    doAnswer(call -> {
      entered.countDown();
      assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
      return null;
    }).when(storage).delete("first");
    var worker = Executors.newSingleThreadExecutor();
    try {
      var task = worker.submit(job::cleanup);
      assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
      enqueue("later");
      release.countDown();
      task.get(10, TimeUnit.SECONDS);
      assertThat(keys()).containsExactly("later");
      verify(storage, times(1)).delete("first");
    } finally {
      release.countDown();
      worker.shutdownNow();
      assertThat(worker.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  void secondWorkerSkipsLockedKeyAndDeletesNewUnclaimedKeyWithoutDoubleWork() throws Exception {
    enqueue("locked");
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    doAnswer(call -> {
      entered.countDown();
      assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
      return null;
    }).when(storage).delete("locked");
    var workers = Executors.newFixedThreadPool(2);
    try {
      var first = workers.submit(job::cleanup);
      assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
      enqueue("unlocked");
      var second = workers.submit(job::cleanup);
      second.get(5, TimeUnit.SECONDS);
      assertThat(keys()).containsExactly("locked");
      verify(storage, times(1)).delete("unlocked");
      release.countDown();
      first.get(10, TimeUnit.SECONDS);
      assertThat(keys()).isEmpty();
      verify(storage, times(1)).delete("locked");
    } finally {
      release.countDown();
      workers.shutdownNow();
      assertThat(workers.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  void cleanupUsesBoundedBatchAndLeavesRemainingWorkForNextRun() {
    for (int i = 0; i < 105; i++) enqueue("batch/" + i);

    job.cleanup();

    assertThat(keys()).hasSize(5);
    verify(storage, times(100)).delete(anyString());
    job.cleanup();
    assertThat(keys()).isEmpty();
    verify(storage, times(105)).delete(anyString());
  }

  @Test
  void fullBatchOfUnavailableFilesCannotStarveHealthyFileBehindIt() {
    jdbc.update("INSERT INTO file_cleanup(file_key,created_at) "
        + "SELECT 'poison/' || n, clock_timestamp()-interval '2 minutes' FROM generate_series(1,100) n");
    jdbc.update("INSERT INTO file_cleanup(file_key,created_at) VALUES ('healthy',clock_timestamp()-interval '1 minute')");
    doAnswer(call -> {
      if (((String) call.getArgument(0)).startsWith("poison/")) throw new IllegalStateException("unavailable file");
      return null;
    }).when(storage).delete(anyString());

    job.cleanup();
    assertThat(keys()).hasSize(101).contains("healthy");
    job.cleanup();

    assertThat(keys()).hasSize(100).doesNotContain("healthy");
    verify(storage, times(1)).delete("healthy");
  }

  private void enqueue(String key) { jdbc.update("INSERT INTO file_cleanup(file_key) VALUES (?)", key); }
  private java.util.List<String> keys() {
    return jdbc.queryForList("SELECT file_key FROM file_cleanup ORDER BY file_key", String.class);
  }
}
