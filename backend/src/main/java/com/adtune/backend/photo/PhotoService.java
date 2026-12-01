package com.adtune.backend.photo;

import com.adtune.backend.db.AppUser;
import com.adtune.backend.db.Listing;
import com.adtune.backend.db.ListingRepository;
import com.adtune.backend.db.ListingStatus;
import com.adtune.backend.db.Photo;
import com.adtune.backend.db.PhotoRepository;
import com.adtune.backend.listing.ListingMutationGuard;
import com.adtune.backend.photo.correction.PhotoCorrectionStateService;
import com.adtune.backend.web.ApiProblem;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Фотографии объявления: загрузка с мгновенным превью, удаление, выдача
 * контента. Оценку нейросеть проставит позже (статус processing до анализа),
 * лимиты и коды ошибок зафиксированы фронтендом (features/listing-photos).
 */
@Service
public class PhotoService {

  private static final Logger log = LoggerFactory.getLogger(PhotoService.class);

  /** Лимиты из требований: до 20 фото, до 15 МБ, JPG/PNG. */
  static final int MAX_PHOTOS = 20;
  public static final int MAX_SIZE_BYTES = 15_000_000;
  static final String ANALYSIS_FAILED =
      "Не удалось оценить фотографию. Удалите её и загрузите заново.";
  static final String ANALYSIS_TIMEOUT =
      "Время оценки фотографии истекло. Удалите её и загрузите заново.";

  private final PhotoRepository photos;
  private final ListingRepository listings;
  private final ListingMutationGuard mutations;
  private final PhotoCorrectionStateService corrections;
  private final PhotoStorage storage;
  private final ThumbnailGenerator thumbnails;
  private final com.adtune.backend.ai.PhotoAnalysisClient analysisClient;
  private final java.util.concurrent.ExecutorService executor;
  private final long analysisTimeoutMillis;
  private final TransactionTemplate withoutTransaction;
  private final TransactionTemplate separateTransaction;
  @org.springframework.beans.factory.annotation.Value("${adtune.ai-tasks.async:true}")
  private boolean async;

  public PhotoService(PhotoRepository photos, ListingRepository listings,
      ListingMutationGuard mutations, PhotoCorrectionStateService corrections,
      PhotoStorage storage, ThumbnailGenerator thumbnails,
      com.adtune.backend.ai.PhotoAnalysisClient analysisClient,
      @org.springframework.beans.factory.annotation.Qualifier("aiExecutor")
      java.util.concurrent.ExecutorService executor,
      PlatformTransactionManager transactionManager,
      @Value("${photo.analysis-timeout:5m}") Duration analysisTimeout) {
    this.photos = photos;
    this.listings = listings;
    this.mutations = mutations;
    this.corrections = corrections;
    this.storage = storage;
    this.thumbnails = thumbnails;
    this.analysisClient = analysisClient;
    this.executor = executor;
    this.analysisTimeoutMillis = analysisTimeout.toMillis();
    if (analysisTimeoutMillis <= 0) {
      throw new IllegalArgumentException("photo.analysis-timeout must be at least 1ms.");
    }
    this.withoutTransaction = new TransactionTemplate(transactionManager);
    withoutTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
    this.separateTransaction = new TransactionTemplate(transactionManager);
    separateTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  public record MutationResult(int version, PhotoView photo) {
  }

  public record StoredFile(byte[] content, String fileName) {

    public String mimeType() {
      return looksLikePng(content) ? "image/png" : "image/jpeg";
    }
  }

  @Transactional
  public MutationResult upload(AppUser user, UUID listingId, StoredFile file,
      int expectedVersion) {
    Listing listing = ownedListing(user, listingId);
    checkEditable(listing, expectedVersion);
    mutations.requireNoActiveCorrection(listingId);

    if (file.content().length > MAX_SIZE_BYTES || file.content().length == 0) {
      throw new ApiProblem(413, "FILE_TOO_LARGE",
          "Файл слишком большой. Выберите файл до 15 МБ.");
    }
    if (!looksLikeJpeg(file.content()) && !looksLikePng(file.content())) {
      throw new ApiProblem(415, "INVALID_FILE_TYPE",
          "Сервер не распознал JPEG или PNG. Выберите другой файл.");
    }
    if (photos.countByListingId(listingId) >= MAX_PHOTOS) {
      throw new ApiProblem(422, "PHOTO_LIMIT_EXCEEDED",
          "Сервер не смог принять фотографию. Проверьте файл и лимит 20 фото.");
    }
    String fileName = file.fileName() == null || file.fileName().isBlank()
        ? "photo" : file.fileName();

    String extension = looksLikePng(file.content()) ? "png" : "jpg";
    Photo photo = Photo.uploaded(listingId,
        "orig/" + UUID.randomUUID() + "." + extension,
        fileName, file.mimeType(), file.content().length);
    byte[] thumb = thumbnails.thumbnail(file.content());
    photo.attachThumbnail("thumb/" + photo.getId() + ".jpg");
    storage.store(photo.getS3Key(), file.content());
    storage.store(photo.getThumbnailS3Key(), thumb);
    Photo saved = photos.save(photo);

    int newVersion = bumpVersion(listingId, user.getId(), expectedVersion);
    log.info("Фото {} загружено к объявлению {} ({} байт, версия {})",
        saved.getId(), listingId, file.content().length, newVersion);
    submitAnalysis(saved.getId());
    // при синхронном анализе фото уже готово — отдаём свежее состояние из базы
    PhotoView view = photos.findById(saved.getId()).map(PhotoView::of)
        .orElseGet(() -> PhotoView.of(saved));
    return new MutationResult(newVersion, view);
  }

  @Transactional
  public int remove(AppUser user, UUID listingId, UUID photoId, int expectedVersion) {
    Listing listing = ownedListing(user, listingId);
    checkEditable(listing, expectedVersion);
    mutations.requireNoActiveCorrection(listingId);
    Photo photo = photos.findByIdAndListingId(photoId, listingId)
        .orElseThrow(() -> new ApiProblem(404, "NOT_FOUND",
            "Объявление не найдено или фотография больше недоступна."));
    // Строку удаляем здесь, файлы — фоновая задача по file_cleanup (триггер схемы).
    corrections.clearFailedSource(listingId, photoId);
    photos.delete(photo);
    return bumpVersion(listingId, user.getId(), expectedVersion);
  }

  /** Байты файла для выдачи: контент — с исходным типом, превью — JPEG. */
  public record FileContent(byte[] bytes, String mimeType) {
  }

  @Transactional(readOnly = true)
  public FileContent content(AppUser user, UUID listingId, UUID photoId, boolean thumbnail) {
    Photo photo = photos.findIncludingArchivedByIdAndListingId(photoId, listingId)
        .orElseThrow(() -> new ApiProblem(404, "NOT_FOUND",
            "Объявление не найдено или фотография больше недоступна."));
    requireAccess(user, photo.getListingId());
    String key = thumbnail ? photo.getThumbnailS3Key() : photo.getS3Key();
    if (key == null) {
      throw new ApiProblem(404, "NOT_FOUND", "Превью ещё не готово.");
    }
    try {
      String mimeType = thumbnail ? "image/jpeg" : photo.getMimeType();
      return new FileContent(storage.load(key), mimeType);
    } catch (UncheckedIOException e) {
      log.error("Файл {} недоступен в хранилище", key, e);
      throw new ApiProblem(404, "NOT_FOUND",
          "Объявление не найдено или фотография больше недоступна.");
    }
  }

  /** Оценка нейросетью сразу после загрузки, независимо от генерации. */
  private void submitAnalysis(UUID photoId) {
    submitAfterCommit(photoId, () -> analyze(photoId));
  }

  /** Schedule analysis after a caller has committed a replacement photo row. */
  public void analyzeCommitted(UUID photoId) {
    submitAnalysis(photoId);
  }

  /** Асинхронная задача должна видеть данные после коммита транзакции загрузки. */
  private void submitAfterCommit(UUID photoId, Runnable task) {
    if (!async) {
      task.run();
      return;
    }
    if (org.springframework.transaction.support.TransactionSynchronizationManager
        .isSynchronizationActive()) {
      org.springframework.transaction.support.TransactionSynchronizationManager
          .registerSynchronization(new org.springframework.transaction.support.TransactionSynchronization() {
            @Override
            public void afterCommit() {
              // The old transaction's resources may still be bound here;
              // rejection must persist in a separate committed transaction.
              submit(photoId, task, true);
            }
          });
    } else {
      submit(photoId, task, false);
    }
  }

  private void submit(UUID photoId, Runnable task, boolean afterCommit) {
    try {
      executor.submit(task);
    } catch (RuntimeException e) {
      log.error("Не удалось поставить анализ фото {} в очередь", photoId, e);
      failSafely(photoId, ANALYSIS_FAILED, afterCommit);
    }
  }

  /** Any task lost on restart expires using the original upload timestamp. */
  @Scheduled(fixedDelay = 5_000, initialDelay = 5_000)
  @Transactional
  public void sweepExpired() {
    int failed = photos.failExpiredAnalyses(analysisTimeoutMillis, ANALYSIS_TIMEOUT);
    if (failed > 0) {
      log.warn("Сброшено зависших анализов фотографий: {}", failed);
    }
  }

  void analyze(UUID photoId) {
    try {
      // Fetch before suspending a caller transaction: synchronous test uploads
      // can still contain the uncommitted photo, while network/file I/O must
      // not run inside that transaction.
      Photo photo = photos.findProcessingWithinBudget(photoId, analysisTimeoutMillis).orElse(null);
      if (photo == null) {
        failSafely(photoId, ANALYSIS_TIMEOUT, false);
        return;
      }
      var result = withoutTransaction.execute(ignored ->
          analysisClient.analyze(storage.load(photo.getS3Key()), photo.getMimeType()));
      var quality = switch (result.quality()) {
        case 1 -> com.adtune.backend.db.PhotoQuality.unfit;
        case 2 -> com.adtune.backend.db.PhotoQuality.needs_fix;
        default -> com.adtune.backend.db.PhotoQuality.good;
      };
      var improvement = firstApplicable(result.improvements());
      int updated = photos.completeAnalysis(photoId, quality,
          result.qualityReason(), result.scene(), result.description(),
          improvement == null ? null : improvement.type(),
          improvement == null ? null : improvement.instruction(), analysisTimeoutMillis);
      if (updated > 0) {
        log.info("Фото {} проанализировано: quality={}, scene={}, improvement={}",
            photoId, quality, result.scene(),
            improvement == null ? "нет" : improvement.type());
      } else {
        // Completion may have crossed the deadline before the sweep ran.
        failSafely(photoId, ANALYSIS_TIMEOUT, false);
        log.info("Результат анализа фото {} больше не актуален", photoId);
      }
    } catch (RuntimeException e) {
      log.error("Анализ фото {} не удался", photoId, e);
      failSafely(photoId, ANALYSIS_FAILED, false);
    }
  }

  private void failSafely(UUID photoId, String error, boolean newTransaction) {
    Runnable fail = () -> photos.failAnalysis(photoId, error, ANALYSIS_TIMEOUT, analysisTimeoutMillis);
    try {
      if (newTransaction) {
        separateTransaction.executeWithoutResult(ignored -> fail.run());
      } else {
        fail.run();
      }
    } catch (RuntimeException e) {
      // A database outage must not turn an already committed upload into a 500.
      // The durable created_at deadline lets the sweep recover it later.
      log.error("Не удалось сохранить ошибку анализа фото {}; восстановит тайм-аут", photoId, e);
    }
  }

  /** Применимое улучшение: среди can_improve берём первое по порядку енама. */
  static SelectedImprovement firstApplicable(
      List<com.adtune.backend.ai.PhotoAnalysisClient.PhotoAnalysis.Improvement> improvements) {
    if (improvements == null) {
      return null;
    }
    for (com.adtune.backend.db.PhotoImprovement type : com.adtune.backend.db.PhotoImprovement.ordered()) {
      for (var item : improvements) {
        if (!item.canImprove() || !type.name().equals(item.type())) {
          continue;
        }
        String instruction = item.editInstruction();
        if (instruction == null || instruction.isBlank()) {
          continue;
        }
        return new SelectedImprovement(type, instruction.trim());
      }
    }
    return null;
  }

  /** Выбранное улучшение фото: тип и инструкция для редактора. */
  record SelectedImprovement(com.adtune.backend.db.PhotoImprovement type, String instruction) {
  }

  public List<PhotoView> viewsOf(UUID listingId) {
    return photos.findByListingIdOrderByIdAsc(listingId).stream().map(PhotoView::of).toList();
  }

  private Listing ownedListing(AppUser user, UUID listingId) {
    Listing listing = listings.findById(listingId).orElse(null);
    if (listing == null) {
      throw new ApiProblem(404, "NOT_FOUND", "Объявление не найдено.");
    }
    requireAccess(user, listing.getId());
    return mutations.lockOwned(listingId, user.getId());
  }

  /** Фото чужого объявления — 403 (не раскрывать наличие 404'ом здесь не нужно). */
  private void requireAccess(AppUser user, UUID listingId) {
    if (listings.findByIdAndUserId(listingId, user.getId()).isEmpty()) {
      throw new ApiProblem(403, "FORBIDDEN", "Нет доступа к этому объявлению.");
    }
  }

  private void checkEditable(Listing listing, int expectedVersion) {
    if (listing.getStatus() == ListingStatus.generating) {
      throw new ApiProblem(409, "LISTING_BUSY",
          "Идёт генерация. Дождитесь её завершения.", List.of(), listing.getVersion());
    }
    if (listing.getVersion() != expectedVersion) {
      throw new ApiProblem(409, "VERSION_CONFLICT",
          "Объявление изменилось. Загрузите текущую версию.", List.of(), listing.getVersion());
    }
  }

  private int bumpVersion(UUID listingId, UUID userId, int expectedVersion) {
    int rows = listings.bumpVersion(listingId, userId, expectedVersion, OffsetDateTime.now());
    if (rows == 0) {
      Listing fresh = listings.findById(listingId).orElse(null);
      if (fresh == null) {
        throw new ApiProblem(404, "NOT_FOUND", "Объявление не найдено.");
      }
      checkEditable(fresh, expectedVersion);
      throw new IllegalStateException("Не удалось обновить версию объявления");
    }
    return expectedVersion + 1;
  }

  static boolean looksLikeJpeg(byte[] bytes) {
    return bytes.length > 3 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8
        && (bytes[2] & 0xFF) == 0xFF;
  }

  static boolean looksLikePng(byte[] bytes) {
    return bytes.length > 8 && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 0x50
        && bytes[2] == 0x4E && bytes[3] == 0x47;
  }
}
