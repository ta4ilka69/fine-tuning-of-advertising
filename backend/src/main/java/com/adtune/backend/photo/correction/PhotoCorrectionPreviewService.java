package com.adtune.backend.photo.correction;

import com.adtune.backend.photo.PhotoService;
import com.adtune.backend.photo.PhotoStorage;
import com.adtune.backend.web.ApiProblem;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Preview reads do not advertise correction support or enable the UI. */
@Service
public class PhotoCorrectionPreviewService {
  private final JdbcTemplate jdbc;
  private final PhotoStorage storage;

  public PhotoCorrectionPreviewService(JdbcTemplate jdbc, PhotoStorage storage) {
    this.jdbc = jdbc;
    this.storage = storage;
  }

  public PhotoService.FileContent content(UUID userId, UUID listingId, UUID photoId, UUID correctionId) {
    Snapshot snapshot = snapshot(userId, listingId, photoId, correctionId);
    if (!snapshot.status().equals("ready")) {
      throw new ApiProblem(409, "PHOTO_CORRECTION_NOT_READY", "Исправленный вариант ещё не готов.");
    }
    byte[] content;
    try {
      content = storage.load(snapshot.key());
    } catch (RuntimeException e) {
      // Prefer 404 if the preview was discarded or replaced while it was being read.
      snapshot(userId, listingId, photoId, correctionId);
      throw new ApiProblem(503, "PHOTO_CORRECTION_PREVIEW_UNAVAILABLE", "Не удалось прочитать исправленный вариант.");
    }
    if (!snapshot.equals(snapshot(userId, listingId, photoId, correctionId))) throw notFound();
    if (content == null || content.length != snapshot.size()) {
      throw new ApiProblem(503, "PHOTO_CORRECTION_PREVIEW_UNAVAILABLE", "Не удалось прочитать исправленный вариант.");
    }
    return new PhotoService.FileContent(content, snapshot.mime());
  }

  private Snapshot snapshot(UUID userId, UUID listingId, UUID photoId, UUID correctionId) {
    return jdbc.query("""
        SELECT c.status, c.preview_file_key, c.preview_mime_type, c.preview_size_bytes
        FROM listing l JOIN photo_correction c ON c.listing_id = l.id AND c.id = l.photo_correction_id
        WHERE l.id = ? AND l.user_id = ? AND c.source_photo_id = ? AND c.id = ?
        """, (rs, row) -> new Snapshot(rs.getString(1), rs.getString(2), rs.getString(3),
            rs.getInt(4)), listingId, userId, photoId, correctionId)
        .stream().findFirst().orElseThrow(PhotoCorrectionPreviewService::notFound);
  }

  private record Snapshot(String status, String key, String mime, int size) { }

  private static ApiProblem notFound() {
    return new ApiProblem(404, "NOT_FOUND", "Исправленный вариант не найден.");
  }
}
