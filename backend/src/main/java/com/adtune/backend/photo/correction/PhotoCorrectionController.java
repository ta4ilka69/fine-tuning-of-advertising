package com.adtune.backend.photo.correction;

import com.adtune.backend.auth.CurrentUser;
import com.adtune.backend.db.AppUser;
import com.adtune.backend.db.PhotoImprovement;
import com.adtune.backend.config.TrustedOrigin;
import com.adtune.backend.listing.ListingView;
import com.adtune.backend.web.ApiProblem;
import java.util.UUID;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import com.fasterxml.jackson.databind.JsonNode;

@RestController
@RequestMapping("/v1/listings/{listingId}/photos/{photoId}/corrections")
public class PhotoCorrectionController {
  private final PhotoCorrectionExecutionService execution;
  private final PhotoCorrectionStateService state;
  private final PhotoCorrectionApplyService apply;
  private final PhotoCorrectionListingAssembler listings;
  private final TrustedOrigin origin;

  public PhotoCorrectionController(PhotoCorrectionExecutionService execution,
      PhotoCorrectionStateService state, PhotoCorrectionApplyService apply,
      PhotoCorrectionListingAssembler listings, TrustedOrigin origin) {
    this.execution = execution; this.state = state; this.apply = apply; this.listings = listings;
    this.origin = origin;
  }


  @PostMapping
  @org.springframework.transaction.annotation.Transactional
  public ResponseEntity<ListingView> start(@CurrentUser AppUser user,
      @PathVariable UUID listingId, @PathVariable UUID photoId, @RequestBody JsonNode request,
      HttpServletRequest httpRequest) {
    origin.require(httpRequest);
    requireFields(request, "expectedVersion", "expectedCorrectionRevision", "improvementType", "correctionId", "retryCorrectionId");
    if (!request.hasNonNull("expectedVersion") || !request.get("expectedVersion").isIntegralNumber()
        || !request.get("expectedVersion").canConvertToInt() || request.get("expectedVersion").intValue() < 1
        || !request.hasNonNull("expectedCorrectionRevision") || !request.get("expectedCorrectionRevision").isIntegralNumber() || !request.get("expectedCorrectionRevision").canConvertToLong()
        || request.get("expectedCorrectionRevision").longValue() < 0
        || request.get("expectedCorrectionRevision").longValue() > 9007199254740991L
        || !request.hasNonNull("improvementType") || !request.get("improvementType").isTextual()
        || !request.hasNonNull("correctionId") || !request.get("correctionId").isTextual()
        || (request.has("retryCorrectionId") && !request.get("retryCorrectionId").isTextual()))
      throw new ApiProblem(400, "VALIDATION_ERROR", "Укажите все поля запуска исправления.");
    PhotoImprovement type;
    try { type = PhotoImprovement.valueOf(request.get("improvementType").asText()); }
    catch (IllegalArgumentException e) { throw new ApiProblem(422, "PHOTO_CORRECTION_NOT_OFFERED", "Для этой фотографии такое исправление недоступно."); }
    execution.start(listingId, user.getId(), photoId, new PhotoCorrectionStateService.StartCommand(
        request.get("expectedVersion").intValue(), request.get("expectedCorrectionRevision").longValue(), type,
        uuid(request.get("correctionId")), request.has("retryCorrectionId") ? uuid(request.get("retryCorrectionId")) : null));
    return ResponseEntity.accepted().body(listings.get(user.getId(), listingId));
  }

  @DeleteMapping("/{correctionId}")
  @org.springframework.transaction.annotation.Transactional
  public ListingView discard(@CurrentUser AppUser user, @PathVariable UUID listingId,
      @PathVariable UUID photoId, @PathVariable UUID correctionId, @RequestParam(required=false) Integer expectedVersion,
      HttpServletRequest httpRequest) {
    origin.require(httpRequest);
    if (expectedVersion == null || expectedVersion < 1) throw new ApiProblem(400, "VALIDATION_ERROR", "Укажите положительный expectedVersion.");
    state.discard(listingId, user.getId(), correctionId, photoId, expectedVersion);
    return listings.get(user.getId(), listingId);
  }

  @PostMapping("/{correctionId}/apply")
  public ListingView apply(@CurrentUser AppUser user, @PathVariable UUID listingId,
      @PathVariable UUID photoId, @PathVariable UUID correctionId, @RequestBody JsonNode request,
      HttpServletRequest httpRequest) {
    origin.require(httpRequest);
    requireFields(request, "expectedVersion");
    if (!request.hasNonNull("expectedVersion") || !request.get("expectedVersion").isIntegralNumber()
        || !request.get("expectedVersion").canConvertToInt() || request.get("expectedVersion").intValue() < 1)
      throw new ApiProblem(400, "VALIDATION_ERROR", "Укажите expectedVersion.");
    return apply.apply(user, listingId, photoId, correctionId, request.get("expectedVersion").intValue());
  }

  private static UUID uuid(JsonNode node) {
    try {
      String value = node.textValue();
      UUID parsed = UUID.fromString(value);
      if (!parsed.toString().equalsIgnoreCase(value)) throw new IllegalArgumentException();
      return parsed;
    }
    catch (RuntimeException e) { throw new ApiProblem(400, "VALIDATION_ERROR", "Укажите корректный UUID."); }
  }
  private static void requireFields(JsonNode node, String... allowed) {
    if (node == null || !node.isObject()) throw new ApiProblem(400, "VALIDATION_ERROR", "Тело запроса должно быть JSON-объектом.");
    var names = java.util.Set.of(allowed);
    var it = node.fieldNames();
    while (it.hasNext()) if (!names.contains(it.next())) throw new ApiProblem(400, "VALIDATION_ERROR", "Запрос содержит неизвестное поле.");
  }
}
