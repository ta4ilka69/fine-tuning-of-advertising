package com.adtune.backend.photo.correction;

import com.adtune.backend.db.Listing;
import com.adtune.backend.db.ListingStatus;
import com.adtune.backend.db.Photo;
import com.adtune.backend.db.PhotoImprovement;
import com.adtune.backend.db.PhotoRepository;
import com.adtune.backend.listing.ListingMutationGuard;
import com.adtune.backend.web.ApiProblem;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.dao.DuplicateKeyException;

/** Transactional correction lifecycle; image I/O is handled by the execution service. */
@Service
public class PhotoCorrectionStateService {
  private static final String TIMEOUT_DETAIL = "Исправление не завершилось в отведённое время.";
  private final ListingMutationGuard guard;
  private final JdbcTemplate jdbc;
  private final PhotoRepository photos;
  private final PhotoCorrectionRepository corrections;
  private final long timeoutMillis;

  public PhotoCorrectionStateService(ListingMutationGuard guard, JdbcTemplate jdbc,
      PhotoRepository photos, PhotoCorrectionRepository corrections,
      @Value("${photo.correction-timeout:5m}") Duration timeout) {
    this.guard = guard;
    this.jdbc = jdbc;
    this.photos = photos;
    this.corrections = corrections;
    this.timeoutMillis = timeout.toMillis();
    if (timeoutMillis <= 0) throw new IllegalArgumentException("photo.correction-timeout must be positive");
  }

  public record StartCommand(int expectedVersion, long expectedCorrectionRevision,
      PhotoImprovement improvementType, UUID correctionId, UUID retryCorrectionId) { }

  @Transactional
  public PhotoCorrection start(UUID listingId, UUID userId, UUID sourcePhotoId, StartCommand command) {
    Listing listing = guard.lockOwned(listingId, userId);
    checkEditable(listing, command.expectedVersion());
    long revision = revision(listingId);
    if (revision != command.expectedCorrectionRevision()) changed();
    if (command.correctionId() == null || corrections.existsById(command.correctionId())) {
      throw new ApiProblem(409, "PHOTO_CORRECTION_DUPLICATE", "Этот идентификатор попытки уже использовался.");
    }
    UUID currentId = currentId(listingId);
    if (command.retryCorrectionId() == null) {
      if (currentId != null) throw new ApiProblem(409, "PHOTO_CORRECTION_ACTIVE", "Для объявления уже есть текущая попытка исправления.");
    } else {
      if (!command.retryCorrectionId().equals(currentId)) changed();
      PhotoCorrection prior = corrections.findByIdAndListingId(currentId, listingId)
          .orElseThrow(PhotoCorrectionStateService::changedProblem);
      if (prior.getStatus() != CorrectionStatus.failed) changed();
      if (!sourcePhotoId.equals(prior.getSourcePhotoId()) || command.improvementType() != prior.getImprovementType()) changed();
    }
    Photo source = photos.findByIdAndListingId(sourcePhotoId, listingId)
        .orElseThrow(() -> new ApiProblem(404, "NOT_FOUND", "Объявление или исходная фотография не найдены."));
    if (source.getStatus() != com.adtune.backend.db.PhotoStatus.ready
        || source.getImprovementType() != command.improvementType()
        || source.getEditInstruction() == null || source.getEditInstruction().isBlank()) {
      throw new ApiProblem(422, "PHOTO_CORRECTION_NOT_OFFERED", "Для этой фотографии такое исправление недоступно.");
    }
    try {
      jdbc.update("""
          WITH started AS (SELECT clock_timestamp() AS created_at)
          INSERT INTO photo_correction (id, listing_id, source_photo_id, improvement_type,
            instruction, status, created_at, deadline_at)
          SELECT ?, ?, ?, ?, ?, 'processing', created_at,
            created_at + (? * interval '1 millisecond') FROM started
          """, command.correctionId(), listingId, sourcePhotoId, command.improvementType().name(),
          source.getEditInstruction(), timeoutMillis);
    } catch (DuplicateKeyException e) {
      throw new ApiProblem(409, "PHOTO_CORRECTION_DUPLICATE", "Этот идентификатор попытки уже использовался.");
    }
    jdbc.update("UPDATE listing SET photo_correction_id = ?, photo_correction_revision = photo_correction_revision + 1 WHERE id = ?",
        command.correctionId(), listingId);
    return corrections.findById(command.correctionId()).orElseThrow();
  }

  @Transactional
  public void discard(UUID listingId, UUID userId, UUID correctionId, int expectedVersion) {
    discard(listingId, userId, correctionId, null, expectedVersion);
  }

  @Transactional
  public void discard(UUID listingId, UUID userId, UUID correctionId, UUID photoId, int expectedVersion) {
    Listing listing = guard.lockOwned(listingId, userId);
    checkEditable(listing, expectedVersion);
    UUID currentId = currentId(listingId);
    if (!correctionId.equals(currentId)) changed();
    if (photoId != null && corrections.findByIdAndListingId(correctionId, listingId)
        .filter(c -> photoId.equals(c.getSourcePhotoId())).isEmpty()) {
      throw new ApiProblem(404, "NOT_FOUND", "Объявление или исправление не найдены.");
    }
    jdbc.update("""
        INSERT INTO file_cleanup (file_key)
        SELECT preview_file_key FROM photo_correction
        WHERE id = ? AND listing_id = ? AND preview_file_key IS NOT NULL
        ON CONFLICT DO NOTHING
        """, correctionId, listingId);
    jdbc.update("""
        UPDATE photo_correction SET status = 'failed', completed_at = clock_timestamp(),
          preview_file_key = NULL, preview_mime_type = NULL, preview_size_bytes = NULL,
          error_code = 'PHOTO_CORRECTION_DISCARDED', error_detail = 'Исправление отменено.'
        WHERE id = ? AND listing_id = ?
        """, correctionId, listingId);
    clearCurrent(listingId);
  }

  /** Background failure hook. Fails only the still-current processing attempt before its deadline. */
  @Transactional
  public boolean failCurrent(UUID listingId, UUID correctionId, String errorCode, String detail) {
    lockListing(listingId);
    String safeCode = errorCode == null || errorCode.isBlank() ? "PHOTO_CORRECTION_FAILED" : errorCode.trim();
    String safeDetail = detail == null || detail.isBlank() ? "Не удалось исправить фотографию." : detail.trim();
    return corrections.failCurrent(listingId, correctionId, safeCode, safeDetail) > 0;
  }

  /** Restart/deadline hook; locks each listing before its current attempt transition. */
  @Scheduled(fixedDelay = 5_000, initialDelay = 5_000)
  @Transactional
  public int expireExpired() {
    List<UUID> listingIds = jdbc.query("""
        SELECT l.id FROM listing l JOIN photo_correction c
          ON c.listing_id = l.id AND c.id = l.photo_correction_id
        WHERE c.status = 'processing' AND c.deadline_at <= clock_timestamp()
        ORDER BY l.id
        """, (rs, row) -> rs.getObject(1, UUID.class));
    int updated = 0;
    for (UUID listingId : listingIds) {
      lockListing(listingId);
      updated += corrections.failExpiredCurrent(listingId, TIMEOUT_DETAIL);
    }
    return updated;
  }

  /** PhotoService calls while removing an authenticated, already-locked source photo. */
  @Transactional
  public boolean clearFailedSource(UUID listingId, UUID photoId) {
    lockListing(listingId);
    UUID current = currentId(listingId);
    if (current == null) return false;
    jdbc.update("""
        INSERT INTO file_cleanup (file_key)
        SELECT preview_file_key FROM photo_correction
        WHERE id = ? AND listing_id = ? AND source_photo_id = ? AND status = 'failed'
          AND preview_file_key IS NOT NULL
        ON CONFLICT DO NOTHING
        """, current, listingId, photoId);
    int updated = jdbc.update("""
        UPDATE listing l SET photo_correction_id = NULL,
          photo_correction_revision = photo_correction_revision + 1
        WHERE l.id = ? AND l.photo_correction_id = ? AND EXISTS (
          SELECT 1 FROM photo_correction c WHERE c.id = ? AND c.listing_id = l.id
            AND c.source_photo_id = ? AND c.status = 'failed')
        """, listingId, current, current, photoId);
    return updated > 0;
  }

  @Transactional
  public PhotoCorrection getCurrent(UUID listingId, UUID userId) {
    guard.lockOwned(listingId, userId);
    UUID current = currentId(listingId);
    return current == null ? null : corrections.findByIdAndListingId(current, listingId).orElse(null);
  }

  private void clearCurrent(UUID listingId) {
    jdbc.update("UPDATE listing SET photo_correction_id = NULL, photo_correction_revision = photo_correction_revision + 1 WHERE id = ?",
        listingId);
  }

  private UUID currentId(UUID listingId) {
    return jdbc.queryForObject("SELECT photo_correction_id FROM listing WHERE id = ?", UUID.class, listingId);
  }

  private long revision(UUID listingId) {
    return jdbc.queryForObject("SELECT photo_correction_revision FROM listing WHERE id = ?", Long.class, listingId);
  }

  private void lockListing(UUID listingId) {
    jdbc.query("SELECT id FROM listing WHERE id = ? FOR UPDATE", rs -> { }, listingId);
  }

  private static void checkEditable(Listing listing, int expectedVersion) {
    if (listing.getStatus() == ListingStatus.generating) throw new ApiProblem(409, "LISTING_BUSY", "Идёт генерация. Дождитесь её завершения.");
    if (listing.getVersion() != expectedVersion) throw new ApiProblem(409, "VERSION_CONFLICT", "Объявление изменилось. Загрузите текущую версию.", List.of(), listing.getVersion());
  }

  private static void changed() { throw changedProblem(); }
  private static ApiProblem changedProblem() { return new ApiProblem(409, "PHOTO_CORRECTION_CHANGED", "Попытка исправления изменилась."); }
}
