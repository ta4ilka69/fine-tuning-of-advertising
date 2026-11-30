package com.adtune.backend.db;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;

public interface PhotoRepository extends CrudRepository<Photo, UUID> {

  @Query("SELECT * FROM photo WHERE listing_id = :listingId AND archive_for_id IS NULL ORDER BY sort_order, id")
  List<Photo> findByListingIdOrderByIdAsc(UUID listingId);

  @Query("SELECT count(*) FROM photo WHERE listing_id = :listingId AND archive_for_id IS NULL")
  long countByListingId(UUID listingId);

  @Query("SELECT * FROM photo WHERE id = :id AND listing_id = :listingId AND archive_for_id IS NULL")
  Optional<Photo> findByIdAndListingId(UUID id, UUID listingId);

  /** Archived originals remain addressable by their owner until listing deletion. */
  @Query("SELECT * FROM photo WHERE id = :id AND listing_id = :listingId")
  Optional<Photo> findIncludingArchivedByIdAndListingId(UUID id, UUID listingId);

  /** The durable budget includes time waiting in the executor queue. */
  @Query("""
      SELECT * FROM photo WHERE id = :id AND archive_for_id IS NULL AND status = 'processing'
        AND created_at > clock_timestamp() - (:timeoutMillis * interval '1 millisecond')
      """)
  Optional<Photo> findProcessingWithinBudget(UUID id, long timeoutMillis);

  /** A late result, deleted photo or already failed task must never be revived. */
  @Modifying
  @Query("""
      UPDATE photo SET status = 'ready', error = NULL, quality = :quality,
        quality_reason = :qualityReason, scene = :scene, description = :description,
        improvement_type = :improvementType, edit_instruction = :editInstruction
      WHERE id = :id AND archive_for_id IS NULL AND status = 'processing'
        AND created_at > clock_timestamp() - (:timeoutMillis * interval '1 millisecond')
      """)
  int completeAnalysis(UUID id, PhotoQuality quality, String qualityReason, String scene,
      String description, PhotoImprovement improvementType, String editInstruction,
      long timeoutMillis);

  /** Timeout wins if the budget expired before failure was persisted. */
  @Modifying
  @Query("""
      UPDATE photo SET status = 'failed', error = CASE
        WHEN created_at <= clock_timestamp() - (:timeoutMillis * interval '1 millisecond')
          THEN :timeoutError ELSE :error END
      WHERE id = :id AND archive_for_id IS NULL AND status = 'processing'
      """)
  int failAnalysis(UUID id, String error, String timeoutError, long timeoutMillis);

  /** Restart recovery; no paid automatic retry is performed. */
  @Modifying
  @Query("""
      UPDATE photo SET status = 'failed', error = :timeoutError
      WHERE archive_for_id IS NULL AND status = 'processing'
        AND created_at <= clock_timestamp() - (:timeoutMillis * interval '1 millisecond')
      """)
  int failExpiredAnalyses(long timeoutMillis, String timeoutError);
}
