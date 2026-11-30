package com.adtune.backend.listing;

import com.adtune.backend.db.Listing;
import com.adtune.backend.db.ListingRepository;
import com.adtune.backend.web.ApiProblem;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** All content mutations and correction transitions must lock the listing first. */
@Component
public class ListingMutationGuard {

  private final ListingRepository listings;
  private final JdbcTemplate jdbc;

  public ListingMutationGuard(ListingRepository listings, JdbcTemplate jdbc) {
    this.listings = listings;
    this.jdbc = jdbc;
  }

  public Listing lockOwned(UUID listingId, UUID userId) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
      throw new IllegalStateException("Listing mutation lock requires a writable transaction");
    }
    return listings.findOwnedForUpdate(listingId, userId)
        .orElseThrow(() -> new ApiProblem(404, "NOT_FOUND", "Объявление не найдено."));
  }

  /** A failed attempt stays retryable and does not block ordinary mutations. */
  public void requireNoActiveCorrection(UUID listingId) {
    Boolean active = jdbc.queryForObject("""
        SELECT EXISTS (
          SELECT 1 FROM listing l JOIN photo_correction c ON c.id = l.photo_correction_id
          WHERE l.id = ? AND c.listing_id = l.id AND c.status IN ('processing', 'ready')
        )
        """, Boolean.class, listingId);
    if (Boolean.TRUE.equals(active)) {
      throw new ApiProblem(409, "PHOTO_CORRECTION_ACTIVE",
          "Идёт исправление фотографии. Примените результат или откажитесь от него.");
    }
  }
}
