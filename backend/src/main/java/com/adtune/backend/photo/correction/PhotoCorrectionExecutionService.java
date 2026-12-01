package com.adtune.backend.photo.correction;

import com.adtune.backend.ai.PhotoCorrectionClient;
import com.adtune.backend.db.Photo;
import com.adtune.backend.db.PhotoRepository;
import com.adtune.backend.photo.PhotoStorage;
import com.adtune.backend.web.ApiProblem;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Starts durable correction attempts and performs their image work outside database transactions. */
@Service
public class PhotoCorrectionExecutionService {
  private static final Logger log = LoggerFactory.getLogger(PhotoCorrectionExecutionService.class);
  private static final int MAX_RESULT_BYTES = 15_000_000;
  private static final String FAILED_CODE = "PHOTO_CORRECTION_FAILED";
  private static final String FAILED_DETAIL = "Не удалось исправить фотографию.";

  private final PhotoCorrectionStateService state;
  private final PhotoCorrectionClient client;
  private final PhotoRepository photos;
  private final PhotoStorage storage;
  private final JdbcTemplate jdbc;
  private final ExecutorService executor;
  private final TransactionTemplate transactions;
  private final TransactionTemplate withoutTransaction;
  private final Duration timeout;
  private final Set<UUID> queued = ConcurrentHashMap.newKeySet();

  public PhotoCorrectionExecutionService(PhotoCorrectionStateService state,
      PhotoCorrectionClient client, PhotoRepository photos, PhotoStorage storage,
      JdbcTemplate jdbc, @org.springframework.beans.factory.annotation.Qualifier("photoCorrectionExecutor")
      ExecutorService executor, PlatformTransactionManager transactionManager,
      @Value("${photo.correction-timeout:5m}") Duration timeout) {
    this.state = state;
    this.client = client;
    this.photos = photos;
    this.storage = storage;
    this.jdbc = jdbc;
    this.executor = executor;
    this.transactions = new TransactionTemplate(transactionManager);
    this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.withoutTransaction = new TransactionTemplate(transactionManager);
    this.withoutTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
    this.timeout = timeout;
  }

  /** The provider must be configured before state is created, so rejected starts consume no IDs. */
  @Transactional
  public PhotoCorrection start(UUID listingId, UUID userId, UUID sourcePhotoId,
      PhotoCorrectionStateService.StartCommand command) {
    PhotoCorrection correction = state.start(listingId, userId, sourcePhotoId, command);
    if (!client.isConfigured()) {
      throw new ApiProblem(503, "PHOTO_CORRECTION_UNAVAILABLE", "Исправление фотографий временно недоступно.");
    }
    enqueueAfterCommit(correction.getId());
    return correction;
  }

  /** Queue one attempt; its durable claim prevents another worker from paying for it twice. */
  public void dispatch(UUID correctionId) {
    if (correctionId == null || !queued.add(correctionId)) return;
    try {
      executor.submit(() -> {
        try { execute(correctionId); }
        finally { queued.remove(correctionId); }
      });
    } catch (RuntimeException e) {
      queued.remove(correctionId);
      log.error("Не удалось поставить исправление фото {} в очередь", correctionId, e);
      try {
        UUID listingId = listingId(correctionId);
        if (listingId != null) {
          transactions.executeWithoutResult(ignored ->
              state.failCurrent(listingId, correctionId, FAILED_CODE, FAILED_DETAIL));
        }
      } catch (RuntimeException failure) {
        log.warn("Не удалось сохранить ошибку очереди исправления {}; восстановит тайм-аут", correctionId);
      }
    }
  }

  /** Synchronously execute a current processing attempt; useful to schedulers and controlled tests. */
  public void execute(UUID correctionId) {
    withoutTransaction.executeWithoutResult(ignored -> executeWithoutTransaction(correctionId));
  }

  private void executeWithoutTransaction(UUID correctionId) {
    if (!client.isConfigured()) return;
    Claim claim = transactions.execute(ignored -> claim(correctionId));
    if (claim == null) return;
    String intendedKey = "correction/" + correctionId + "/" + UUID.randomUUID() + ".jpg";
    String actualKey = null;
    boolean wrote = false;
    boolean reserved = false;
    try {
      Photo source = photos.findByIdAndListingId(claim.sourcePhotoId(), claim.listingId()).orElse(null);
      if (source == null) throw new IllegalStateException("Исходная фотография больше недоступна.");
      byte[] original = storage.load(source.getS3Key());
      String sourceMime = PhotoCorrectionImageValidator.validate(original);
      PhotoCorrectionClient.CorrectedImage edited = client.edit(original, sourceMime, claim.instruction());
      if (edited == null || edited.content() == null) throw new IllegalArgumentException("Редактор не вернул изображение.");
      byte[] bytes = edited.content();
      if (bytes.length == 0 || bytes.length > MAX_RESULT_BYTES) throw new IllegalArgumentException("Недопустимый размер результата.");
      String mime = PhotoCorrectionImageValidator.validate(bytes);
      transactions.executeWithoutResult(ignored -> reserve(intendedKey, correctionId));
      reserved = true;
      actualKey = storage.store(intendedKey, bytes);
      wrote = true;
      if (!intendedKey.equals(actualKey)) throw new IllegalStateException("Хранилище изменило ключ файла.");
      boolean ready = transactions.execute(ignored -> complete(claim, intendedKey, mime, bytes.length));
      if (!ready) queueArtifact(intendedKey, correctionId);
    } catch (RuntimeException e) {
      log.warn("Исправление фото {} завершилось ошибкой", correctionId);
      if (reserved) {
        try {
          queueArtifact(intendedKey, correctionId);
          if (wrote && actualKey != null && !actualKey.isBlank() && !actualKey.equals(intendedKey)) {
            queueArtifact(actualKey, correctionId);
          }
        } catch (RuntimeException cleanupFailure) {
          log.warn("Не удалось поставить файл исправления {} на очистку; восстановит сверка", correctionId);
        }
      }
      try {
        transactions.executeWithoutResult(ignored -> state.failCurrent(
            claim.listingId(), correctionId, "PHOTO_CORRECTION_FAILED", FAILED_DETAIL));
      } catch (RuntimeException failure) {
        log.warn("Не удалось сохранить ошибку исправления {}; восстановит тайм-аут", correctionId);
      }
    }
  }

  /** Re-enqueues only attempts not yet claimed; claimed paid calls are never repeated. */
  @Scheduled(fixedDelay = 5_000, initialDelay = 5_000)
  public int recoverUnclaimed() {
    if (!client.isConfigured()) return 0;
    List<UUID> ids = jdbc.query("""
        SELECT c.id FROM photo_correction c JOIN listing l
          ON l.id = c.listing_id AND l.photo_correction_id = c.id
        WHERE c.status = 'processing' AND c.execution_started_at IS NULL
          AND c.deadline_at > clock_timestamp()
        ORDER BY c.created_at, c.id LIMIT 100
        """, (rs, row) -> rs.getObject(1, UUID.class));
    ids.forEach(this::dispatch);
    return ids.size();
  }

  /** Collect abandoned in-flight writes after deadline plus grace; never touch retained files. */
  @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
  public int reconcileStaleArtifacts() {
    return transactions.execute(ignored -> {
      int changed = jdbc.update("""
          WITH stale AS (
            SELECT a.file_key FROM photo_correction_artifact a
            LEFT JOIN photo_correction c ON c.id = a.correction_id
            WHERE a.state = 'writing' AND (
              (c.id IS NOT NULL AND clock_timestamp() > GREATEST(c.deadline_at, a.created_at)
                + (? * interval '1 millisecond'))
              OR (c.id IS NULL AND clock_timestamp() > a.created_at + (? * interval '1 millisecond'))
            )
            FOR UPDATE OF a SKIP LOCKED
          )
          UPDATE photo_correction_artifact a SET state = 'delete_pending'
          FROM stale s WHERE a.file_key = s.file_key
          """, timeout.toMillis() * 2, timeout.toMillis() * 3);
      jdbc.update("""
          INSERT INTO file_cleanup(file_key)
          SELECT file_key FROM photo_correction_artifact WHERE state = 'delete_pending'
          ON CONFLICT DO NOTHING
          """);
      return changed;
    });
  }

  private void enqueueAfterCommit(UUID correctionId) {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override public void afterCommit() { dispatch(correctionId); }
      });
    } else dispatch(correctionId);
  }

  private Claim claim(UUID id) {
    UUID listingId = jdbc.query("SELECT listing_id FROM photo_correction WHERE id = ?",
        rs -> rs.next() ? rs.getObject(1, UUID.class) : null, id);
    if (listingId == null) return null;
    if (jdbc.queryForList("SELECT id FROM listing WHERE id = ? FOR UPDATE",
        UUID.class, listingId).isEmpty()) return null;
    List<Claim> current = jdbc.query("""
        SELECT c.source_photo_id, c.instruction
        FROM photo_correction c JOIN listing l
          ON l.id = c.listing_id AND l.photo_correction_id = c.id
        WHERE c.id = ? AND c.listing_id = ? AND c.status = 'processing'
          AND c.execution_started_at IS NULL AND c.deadline_at > clock_timestamp()
        """, (rs, row) -> new Claim(id, listingId,
            rs.getObject(1, UUID.class), rs.getString(2)), id, listingId);
    if (current.isEmpty()) return null;
    Claim claim = current.get(0);
    return jdbc.update("""
        UPDATE photo_correction SET execution_started_at = clock_timestamp()
        WHERE id = ? AND status = 'processing' AND execution_started_at IS NULL
          AND deadline_at > clock_timestamp()
          AND EXISTS (SELECT 1 FROM listing WHERE id = ? AND photo_correction_id = ?)
        """, id, listingId, id) == 1 ? claim : null;
  }

  private void reserve(String key, UUID correctionId) {
    jdbc.update("""
        INSERT INTO photo_correction_artifact(file_key, correction_id, state)
        VALUES (?, ?, 'writing') ON CONFLICT (file_key) DO NOTHING
        """, key, correctionId);
  }

  private boolean complete(Claim claim, String key, String mime, int size) {
    if (jdbc.queryForList("SELECT id FROM listing WHERE id = ? FOR UPDATE",
        UUID.class, claim.listingId()).isEmpty()) return false;
    List<String> reserved = jdbc.query("""
        SELECT state FROM photo_correction_artifact WHERE file_key = ? FOR UPDATE
        """, (rs, row) -> rs.getString(1), key);
    if (reserved.isEmpty() || !"writing".equals(reserved.get(0))) return false;
    int changed = jdbc.update("""
        UPDATE photo_correction c SET status = 'ready', completed_at = clock_timestamp(),
          preview_file_key = ?, preview_mime_type = ?, preview_size_bytes = ?
        WHERE c.id = ? AND c.listing_id = ? AND c.status = 'processing'
          AND c.deadline_at > clock_timestamp()
          AND EXISTS (SELECT 1 FROM listing l WHERE l.id = c.listing_id AND l.photo_correction_id = c.id)
        """, key, mime, size, claim.id(), claim.listingId());
    if (changed == 1) {
      jdbc.update("UPDATE photo_correction_artifact SET state = 'retained' WHERE file_key = ?", key);
      return true;
    }
    return false;
  }

  private void queueArtifact(String key, UUID correctionId) {
    transactions.executeWithoutResult(ignored -> {
      jdbc.update("""
          INSERT INTO photo_correction_artifact(file_key, correction_id, state)
          VALUES (?, ?, 'delete_pending')
          ON CONFLICT (file_key) DO UPDATE SET state = 'delete_pending'
          """, key, correctionId);
      jdbc.update("INSERT INTO file_cleanup(file_key) VALUES (?) ON CONFLICT DO NOTHING", key);
    });
  }

  private UUID listingId(UUID correctionId) {
    return jdbc.query("SELECT listing_id FROM photo_correction WHERE id = ?",
        rs -> rs.next() ? rs.getObject(1, UUID.class) : null, correctionId);
  }

  private record Claim(UUID id, UUID listingId, UUID sourcePhotoId, String instruction) { }
}
