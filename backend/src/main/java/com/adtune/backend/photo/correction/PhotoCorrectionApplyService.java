package com.adtune.backend.photo.correction;

import com.adtune.backend.db.AppUser;
import com.adtune.backend.db.Photo;
import com.adtune.backend.db.PhotoRepository;
import com.adtune.backend.listing.ListingMutationGuard;
import com.adtune.backend.listing.ListingView;
import com.adtune.backend.photo.PhotoService;
import com.adtune.backend.photo.PhotoStorage;
import com.adtune.backend.photo.ThumbnailGenerator;
import com.adtune.backend.web.ApiProblem;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Stages replacement files outside transactions, then installs them atomically. */
@Service
public class PhotoCorrectionApplyService {
  private final JdbcTemplate jdbc;
  private final PhotoRepository photos;
  private final PhotoStorage storage;
  private final ThumbnailGenerator thumbnails;
  private final ListingMutationGuard guard;
  private final PhotoCorrectionListingAssembler assembler;
  private final PhotoService photoService;
  private final TransactionTemplate tx;
  private final TransactionTemplate snapshotTx;

  public PhotoCorrectionApplyService(JdbcTemplate jdbc, PhotoRepository photos, PhotoStorage storage,
      ThumbnailGenerator thumbnails, ListingMutationGuard guard,
      PhotoCorrectionListingAssembler assembler, PhotoService photoService,
      PlatformTransactionManager manager) {
    this.jdbc = jdbc; this.photos = photos; this.storage = storage; this.thumbnails = thumbnails;
    this.guard = guard; this.assembler = assembler; this.photoService = photoService;
    this.tx = new TransactionTemplate(manager);
    this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.snapshotTx = new TransactionTemplate(manager);
    this.snapshotTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.snapshotTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
  }

  @org.springframework.transaction.annotation.Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
  public ListingView apply(AppUser user, UUID listingId, UUID photoId, UUID correctionId,
      int expectedVersion) {
    Stage metadata = snapshotTx.execute(status -> snapshot(user.getId(), listingId, photoId, correctionId, expectedVersion));
    byte[] corrected;
    try { corrected = storage.load(metadata.previewKey()); }
    catch (RuntimeException e) {
      throw new ApiProblem(503, "PHOTO_CORRECTION_PREVIEW_UNAVAILABLE", "Не удалось прочитать исправленный вариант.");
    }
    if (corrected == null || corrected.length != metadata.size() || corrected.length == 0
        || corrected.length > PhotoCorrectionImageValidator.MAX_BYTES)
      throw new ApiProblem(503, "PHOTO_CORRECTION_PREVIEW_UNAVAILABLE", "Не удалось прочитать исправленный вариант.");
    String actualMime;
    try { actualMime = PhotoCorrectionImageValidator.validate(corrected); }
    catch (RuntimeException e) {
      throw new ApiProblem(503, "PHOTO_CORRECTION_PREVIEW_UNAVAILABLE", "Не удалось прочитать исправленный вариант.");
    }
    if (!actualMime.equals(metadata.mime()))
      throw new ApiProblem(503, "PHOTO_CORRECTION_PREVIEW_UNAVAILABLE", "Не удалось прочитать исправленный вариант.");
    Stage stage = new Stage(metadata.source(), corrected, metadata.mime(), metadata.size(), metadata.version(),
        metadata.correctionId(), metadata.previewKey());
    UUID newId = com.adtune.backend.db.UuidV7.generate();
    String sourceExt = "image/png".equals(stage.mime()) ? "png" : "jpg";
    String originalKey = "orig/" + UUID.randomUUID() + "." + sourceExt;
    String thumbnailKey = "thumb/" + UUID.randomUUID() + ".jpg";
    byte[] thumb = thumbnails.thumbnail(stage.bytes());
    ListingView view;
    String actualOriginal = null;
    String actualThumbnail = null;
    try {
      reserve(originalKey, correctionId);
      reserve(thumbnailKey, correctionId);
      actualOriginal = storage.store(originalKey, stage.bytes());
      if (!originalKey.equals(actualOriginal)) throw new IllegalStateException("Storage changed key");
      actualThumbnail = storage.store(thumbnailKey, thumb);
      if (!thumbnailKey.equals(actualThumbnail)) throw new IllegalStateException("Storage changed key");
      view = tx.execute(status -> install(user, stage, newId, originalKey, thumbnailKey));
    } catch (RuntimeException e) {
      queueDelete(originalKey);
      queueDelete(thumbnailKey);
      if (actualOriginal != null && !originalKey.equals(actualOriginal)) queueDelete(actualOriginal);
      if (actualThumbnail != null && !thumbnailKey.equals(actualThumbnail)) queueDelete(actualThumbnail);
      throw e;
    }
    try { photoService.analyzeCommitted(newId); }
    catch (RuntimeException ignored) { /* The committed photo remains active; timeout recovery handles analysis. */ }
    return view;
  }

  private Stage snapshot(UUID userId, UUID listingId, UUID photoId, UUID correctionId, int expectedVersion) {
    // Owner is established before readiness/config checks, preventing existence leaks.
    var listing = jdbc.query("SELECT version, status, photo_correction_id FROM listing WHERE id=? AND user_id=?",
        (rs, row) -> new Object[] {rs.getInt(1), rs.getString(2), rs.getObject(3, UUID.class)}, listingId, userId)
        .stream().findFirst().orElseThrow(PhotoCorrectionApplyService::notFound);
    if (listing[2] == null || !correctionId.equals(listing[2])) throw changed();
    if ("generating".equals(listing[1])) throw new ApiProblem(409, "LISTING_BUSY", "Идёт генерация. Дождитесь её завершения.");
    if (!expectedVersionEquals((Integer) listing[0], expectedVersion)) throw versionConflict((Integer) listing[0]);
    Photo source = photos.findByIdAndListingId(photoId, listingId).orElseThrow(PhotoCorrectionApplyService::notFound);
    UUID correctionSource = jdbc.query("SELECT source_photo_id FROM photo_correction WHERE id=? AND listing_id=?",
        (rs, row) -> rs.getObject(1, UUID.class), correctionId, listingId).stream().findFirst().orElse(null);
    if (!photoId.equals(correctionSource)) throw notFound();
    return jdbc.query("""
        SELECT c.preview_file_key, c.preview_mime_type, c.preview_size_bytes
        FROM photo_correction c JOIN listing l ON l.id=c.listing_id AND l.photo_correction_id=c.id
        WHERE c.id=? AND c.listing_id=? AND c.source_photo_id=? AND c.status='ready'
        """, (rs, row) -> new Stage(source, null, rs.getString(2),
            rs.getInt(3), expectedVersion, correctionId, rs.getString(1)), correctionId, listingId, photoId).stream().findFirst()
        .orElseThrow(() -> new ApiProblem(409, "PHOTO_CORRECTION_NOT_READY", "Исправленный вариант ещё не готов."));
  }

  private ListingView install(AppUser user, Stage stage, UUID newId, String originalKey, String thumbnailKey) {
    var listing = guard.lockOwned(stage.source().getListingId(), user.getId());
    if (listing.getVersion() != stage.version()) throw versionConflict(listing.getVersion());
    List<String> reserved = jdbc.query("""
        SELECT state FROM photo_correction_artifact WHERE file_key IN (?, ?) ORDER BY file_key FOR UPDATE
        """, (rs, row) -> rs.getString(1), originalKey, thumbnailKey);
    Boolean queued = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM file_cleanup WHERE file_key IN (?, ?))",
        Boolean.class, originalKey, thumbnailKey);
    if (reserved.size() != 2 || reserved.stream().anyMatch(s -> !"writing".equals(s)) || Boolean.TRUE.equals(queued))
      throw new ApiProblem(409, "PHOTO_CORRECTION_CHANGED", "Попытка исправления изменилась.");
    UUID correctionId = jdbc.query("SELECT photo_correction_id FROM listing WHERE id=?",
        (rs, row) -> rs.getObject(1, UUID.class), listing.getId()).stream().findFirst().orElse(null);
    if (!stage.correctionId().equals(correctionId)) throw changed();
    var corr = jdbc.query("SELECT status, source_photo_id, preview_file_key FROM photo_correction WHERE id=? AND listing_id=?",
        (rs, row) -> new Object[] {rs.getString(1), rs.getObject(2, UUID.class), rs.getString(3)}, correctionId, listing.getId())
        .stream().findFirst().orElseThrow(PhotoCorrectionApplyService::changed);
    if (!"ready".equals(corr[0]) || !stage.source().getId().equals(corr[1]) || !stage.previewKey().equals(corr[2]))
      throw new ApiProblem(409, "PHOTO_CORRECTION_NOT_READY", "Исправленный вариант ещё не готов.");
    jdbc.update("UPDATE photo SET archive_for_id=? WHERE id=? AND listing_id=? AND archive_for_id IS NULL",
        newId, stage.source().getId(), listing.getId());
    jdbc.update("""
        INSERT INTO photo(id, listing_id, sort_order, s3_key, thumbnail_s3_key, file_name, mime_type,
          size_bytes, status, quality, quality_reason, scene, description, improvement_type, edit_instruction)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'processing', NULL, NULL, NULL, NULL, NULL, NULL)
        """, newId, listing.getId(), stage.source().getSortOrder(), originalKey, thumbnailKey,
        stage.source().getFileName(), stage.mime(), stage.bytes().length);
    int changed = jdbc.update("""
        UPDATE listing SET version=version+1, status='draft', generation_error=NULL,
          generation_started_at=NULL, updated_at=clock_timestamp(), photo_correction_id=NULL,
          photo_correction_revision=photo_correction_revision+1
        WHERE id=? AND version=? AND status<>'generating' AND photo_correction_id=?
        """, listing.getId(), stage.version(), correctionId);
    if (changed != 1) throw versionConflict(listing.getVersion());
    jdbc.update("""
        UPDATE photo_correction SET status='failed', completed_at=clock_timestamp(),
          preview_file_key=NULL, preview_mime_type=NULL, preview_size_bytes=NULL,
          error_code='PHOTO_CORRECTION_APPLIED', error_detail='Исправление применено.'
        WHERE id=? AND listing_id=? AND status='ready'
        """, correctionId, listing.getId());
    jdbc.update("DELETE FROM photo_correction_artifact WHERE file_key IN (?, ?)", originalKey, thumbnailKey);
    return assembler.get(user.getId(), listing.getId());
  }

  private void reserve(String key, UUID correctionId) {
    jdbc.update("INSERT INTO photo_correction_artifact(file_key, correction_id, state) VALUES (?, ?, 'writing')", key, correctionId);
  }
  private void queueDelete(String key) {
    tx.executeWithoutResult(s -> {
      // Handoff deletes these reservation rows in the install transaction. Locking
      // first waits out an ambiguous commit; use fresh statements after that wait
      // so their snapshots can see an installed photo before scheduling cleanup.
      jdbc.query("SELECT file_key FROM photo_correction_artifact WHERE file_key=? FOR UPDATE",
          (rs, row) -> rs.getString(1), key);
      jdbc.update("""
          UPDATE photo_correction_artifact SET state='delete_pending' WHERE file_key=?
            AND NOT EXISTS (SELECT 1 FROM photo WHERE s3_key=? OR thumbnail_s3_key=?)
          """, key, key, key);
      jdbc.update("""
          INSERT INTO file_cleanup(file_key)
          SELECT ? WHERE NOT EXISTS (SELECT 1 FROM photo WHERE s3_key=? OR thumbnail_s3_key=?)
          ON CONFLICT DO NOTHING
          """, key, key, key);
    });
  }
  private static boolean expectedVersionEquals(int current, int expected) { return current == expected; }
  private static ApiProblem notFound() { return new ApiProblem(404, "NOT_FOUND", "Объявление или исправление не найдены."); }
  private static ApiProblem changed() { return new ApiProblem(409, "PHOTO_CORRECTION_CHANGED", "Попытка исправления изменилась."); }
  private static ApiProblem versionConflict(int version) { return new ApiProblem(409, "VERSION_CONFLICT", "Объявление изменилось. Загрузите текущую версию.", List.of(), version); }
  private record Stage(Photo source, byte[] bytes, String mime, int size, int version,
      UUID correctionId, String previewKey) { }
}
