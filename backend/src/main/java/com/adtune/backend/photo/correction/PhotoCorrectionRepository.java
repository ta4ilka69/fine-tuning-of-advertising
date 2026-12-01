package com.adtune.backend.photo.correction;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;

public interface PhotoCorrectionRepository extends CrudRepository<PhotoCorrection, UUID> {
  Optional<PhotoCorrection> findByIdAndListingId(UUID id, UUID listingId);

  @Query("SELECT * FROM photo_correction WHERE listing_id = :listingId ORDER BY created_at, id")
  List<PhotoCorrection> findHistory(UUID listingId);

  @Modifying
  @Query("""
      UPDATE photo_correction SET status = 'failed', completed_at = clock_timestamp(),
        error_code = :errorCode, error_detail = :errorDetail
      WHERE id = :id AND listing_id = :listingId AND status = 'processing'
        AND deadline_at > clock_timestamp()
        AND EXISTS (SELECT 1 FROM listing WHERE id = :listingId AND photo_correction_id = :id)
      """)
  int failCurrent(UUID listingId, UUID id, String errorCode, String errorDetail);

  @Modifying
  @Query("""
      UPDATE photo_correction SET status = 'failed', completed_at = clock_timestamp(),
        error_code = 'PHOTO_CORRECTION_TIMEOUT', error_detail = :timeoutDetail
      WHERE listing_id = :listingId AND status = 'processing' AND deadline_at <= clock_timestamp()
        AND EXISTS (SELECT 1 FROM listing WHERE id = photo_correction.listing_id
          AND photo_correction_id = photo_correction.id)
      """)
  int failExpiredCurrent(UUID listingId, String timeoutDetail);
}
