package com.adtune.backend.photo.correction;

import com.adtune.backend.ai.PhotoCorrectionClient;
import com.adtune.backend.db.PhotoImprovement;
import com.adtune.backend.listing.ListingView;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Adds the durable correction snapshot to full listing responses. */
@Service
public class PhotoCorrectionListingAssembler {
  private final JdbcTemplate jdbc;
  private final PhotoCorrectionClient client;
  private final com.adtune.backend.db.PhotoRepository photos;
  public PhotoCorrectionListingAssembler(JdbcTemplate jdbc, PhotoCorrectionClient client,
      com.adtune.backend.db.PhotoRepository photos) {
    this.jdbc = jdbc; this.client = client; this.photos = photos;
  }

  public ListingView withCorrection(ListingView view) {
    UUID listingId = UUID.fromString(view.id());
    var row = jdbc.query("""
        SELECT l.photo_correction_revision, c.id, c.source_photo_id, c.improvement_type,
          c.status, c.created_at, c.deadline_at, c.error_code, c.error_detail
        FROM listing l LEFT JOIN photo_correction c
          ON c.listing_id=l.id AND c.id=l.photo_correction_id WHERE l.id=?
        """, (rs, n) -> new Object[] {rs.getLong(1), rs.getObject(2, UUID.class),
          rs.getObject(3, UUID.class), rs.getString(4), rs.getString(5),
          rs.getObject(6, OffsetDateTime.class), rs.getObject(7, OffsetDateTime.class),
          rs.getString(8), rs.getString(9)}, listingId).stream().findFirst().orElse(null);
    if (row == null) return view;
    long revision = (Long) row[0];
    UUID correctionId = (UUID) row[1];
    if (!client.isConfigured() && correctionId == null && revision == 0) return view;
    PhotoCorrectionView correction = null;
    if (correctionId != null) {
      Map<String, Object> error = row[7] == null ? null : Map.of("type", "about:blank",
          "title", row[8], "status", 422, "code", row[7], "requestId", UUID.randomUUID().toString());
      correction = new PhotoCorrectionView(correctionId.toString(), ((UUID) row[2]).toString(),
          PhotoImprovement.valueOf((String) row[3]), (String) row[4],
          "ready".equals(row[4]) ? "/api/v1/listings/" + listingId + "/photos/"
              + row[2] + "/corrections/" + correctionId + "/preview" : null, error);
    }
    return view.withPhotoCorrection(revision, correction);
  }

  @org.springframework.transaction.annotation.Transactional(readOnly = true,
      isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
  public ListingView get(UUID userId, UUID listingId) {
    var fields = jdbc.query("SELECT * FROM listing WHERE id=? AND user_id=?", (rs,n) ->
        ListingView.ofFields(listingId, rs.getInt("version"),
            com.adtune.backend.db.ListingStatus.valueOf(rs.getString("status")),
            readJson(rs.getString("data")), readJson(rs.getString("result")),
            rs.getString("generation_error"), rs.getObject("created_at", OffsetDateTime.class),
            rs.getObject("updated_at", OffsetDateTime.class)), listingId, userId);
    if (fields.isEmpty()) throw new com.adtune.backend.web.ApiProblem(404,"NOT_FOUND","Объявление не найдено.");
    var base = fields.get(0).withPhotos(photos.findByListingIdOrderByIdAsc(listingId)
        .stream().map(com.adtune.backend.photo.PhotoView::of).toList());
    return withCorrection(base);
  }

  private static com.fasterxml.jackson.databind.JsonNode readJson(String text) {
    if (text == null) return null;
    try { return new com.fasterxml.jackson.databind.ObjectMapper().readTree(text); }
    catch (Exception e) { throw new IllegalStateException(e); }
  }
}
