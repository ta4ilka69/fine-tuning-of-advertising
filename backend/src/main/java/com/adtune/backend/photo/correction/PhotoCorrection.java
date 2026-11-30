package com.adtune.backend.photo.correction;

import com.adtune.backend.db.PhotoImprovement;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;

/** Durable state for one client-identified correction attempt. */
@Table("photo_correction")
public class PhotoCorrection {
  @Id private UUID id;
  private UUID listingId;
  private UUID sourcePhotoId;
  private PhotoImprovement improvementType;
  private String instruction;
  private CorrectionStatus status;
  private OffsetDateTime createdAt;
  private OffsetDateTime deadlineAt;
  private OffsetDateTime completedAt;
  private String previewFileKey;
  private String previewMimeType;
  private Integer previewSizeBytes;
  private String errorCode;
  private String errorDetail;

  public UUID getId() { return id; }
  public UUID getListingId() { return listingId; }
  public UUID getSourcePhotoId() { return sourcePhotoId; }
  public PhotoImprovement getImprovementType() { return improvementType; }
  public String getInstruction() { return instruction; }
  public CorrectionStatus getStatus() { return status; }
  public OffsetDateTime getCreatedAt() { return createdAt; }
  public OffsetDateTime getDeadlineAt() { return deadlineAt; }
  public OffsetDateTime getCompletedAt() { return completedAt; }
  public String getPreviewFileKey() { return previewFileKey; }
  public String getPreviewMimeType() { return previewMimeType; }
  public Integer getPreviewSizeBytes() { return previewSizeBytes; }
  public String getErrorCode() { return errorCode; }
  public String getErrorDetail() { return errorDetail; }
}
