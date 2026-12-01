package com.adtune.backend.photo.correction;

import com.adtune.backend.auth.CurrentUser;
import com.adtune.backend.db.AppUser;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/listings/{listingId}/photos/{photoId}/corrections/{correctionId}")
public class PhotoCorrectionPreviewController {
  private final PhotoCorrectionPreviewService service;

  public PhotoCorrectionPreviewController(PhotoCorrectionPreviewService service) {
    this.service = service;
  }

  @GetMapping("/preview")
  public ResponseEntity<byte[]> preview(@CurrentUser AppUser user, @PathVariable UUID listingId,
      @PathVariable UUID photoId, @PathVariable UUID correctionId) {
    var content = service.content(user.getId(), listingId, photoId, correctionId);
    return ResponseEntity.ok().header("Cache-Control", "private, no-store")
        .contentType(MediaType.parseMediaType(content.mimeType())).body(content.bytes());
  }
}
