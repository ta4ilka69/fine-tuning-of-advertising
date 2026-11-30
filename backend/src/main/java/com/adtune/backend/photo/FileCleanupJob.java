package com.adtune.backend.photo;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Фоновая очистка: триггер схемы складывает ключи удалённых файлов в
 * file_cleanup (включая каскадные удаления), здесь они стираются из хранилища.
 */
@Component
public class FileCleanupJob {

  private static final Logger log = LoggerFactory.getLogger(FileCleanupJob.class);
  static final int BATCH_SIZE = 100;

  private final JdbcTemplate jdbc;
  private final PhotoStorage storage;

  public FileCleanupJob(JdbcTemplate jdbc, PhotoStorage storage) {
    this.jdbc = jdbc;
    this.storage = storage;
  }

  @Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
  @Transactional
  public void cleanup() {
    List<String> keys = jdbc.queryForList(
        """
        SELECT c.file_key FROM file_cleanup c
        WHERE NOT EXISTS (
          SELECT 1 FROM photo_correction_artifact a
          WHERE a.file_key = c.file_key AND a.state IN ('writing', 'retained')
        ) ORDER BY c.created_at, c.file_key
        LIMIT ? FOR UPDATE SKIP LOCKED
        """, String.class, BATCH_SIZE);
    int deleted = 0;
    for (String key : keys) {
      try {
        storage.delete(key);
      } catch (RuntimeException e) {
        log.warn("Не удалось удалить файл {} из хранилища, повторим позже: {}", key, e.getMessage());
        // Move failed entries behind other work so a full batch of unavailable
        // files cannot indefinitely starve newly queued healthy entries.
        jdbc.update("UPDATE file_cleanup SET created_at = clock_timestamp() WHERE file_key = ?", key);
        continue;
      }
      deleted += jdbc.update("DELETE FROM file_cleanup WHERE file_key = ?", key);
      jdbc.update("DELETE FROM photo_correction_artifact WHERE file_key = ? AND state = 'delete_pending'", key);
    }
    if (deleted > 0) {
      log.info("Очистка хранилища: удалено {} файлов", deleted);
    }
  }
}
