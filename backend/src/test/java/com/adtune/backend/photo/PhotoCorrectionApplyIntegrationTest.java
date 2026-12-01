package com.adtune.backend.photo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.adtune.backend.ai.PhotoAnalysisClient;
import com.adtune.backend.ai.PhotoCorrectionClient;
import com.adtune.backend.auth.AuthService;
import com.adtune.backend.db.AppUser;
import com.adtune.backend.photo.correction.PhotoCorrectionExecutionService;
import com.adtune.backend.support.IsolatedPostgres;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** HTTP-level correction lifecycle and atomic photo replacement against isolated PostgreSQL. */
@SpringBootTest(properties = "adtune.ai-tasks.async=true")
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "DB_TEST_URL", matches = ".+")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PhotoCorrectionApplyIntegrationTest {
  private static final IsolatedPostgres DATABASE = new IsolatedPostgres();
  private static final Path PHOTO_DIR;
  private static final String DATA = "{\"deal\":{\"type\":\"sale\",\"price\":125000},"
      + "\"object\":{\"type\":\"flat\",\"totalArea\":42,\"roomsCount\":2},"
      + "\"location\":{\"address\":\"Москва\"}}";
  static {
    try { PHOTO_DIR = Files.createTempDirectory("photo-correction-apply-"); }
    catch (Exception e) { throw new ExceptionInInitializerError(e); }
  }

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", DATABASE::url);
    registry.add("photo.dir", () -> PHOTO_DIR.toString());
  }

  @AfterAll
  static void closeDatabase() throws Exception { DATABASE.close(); }

  @Autowired JdbcTemplate jdbc;
  @Autowired AuthService auth;
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired PhotoCorrectionExecutionService execution;
  @MockitoBean PhotoCorrectionClient correctionClient;
  @MockitoBean PhotoAnalysisClient analysisClient;
  @MockitoBean(name = "photoCorrectionExecutor") ExecutorService correctionExecutor;
  @MockitoBean(name = "aiExecutor") ExecutorService aiExecutor;

  private AppUser owner;
  private String token;
  private UUID listing;
  private UUID photo;
  private String originalKey;
  private String thumbnailKey;
  private final List<Runnable> correctionTasks = new ArrayList<>();
  private final List<Runnable> analysisTasks = new ArrayList<>();

  @BeforeEach
  void setUp() throws Exception {
    jdbc.update("DELETE FROM users");
    correctionTasks.clear();
    analysisTasks.clear();
    var login = auth.register("corr.apply." + UUID.randomUUID().toString().substring(0, 8), "long-password-12");
    owner = login.user(); token = login.token(); listing = UUID.randomUUID(); photo = UUID.randomUUID();
    originalKey = "orig/" + photo + ".png"; thumbnailKey = "thumb/" + photo + ".jpg";
    jdbc.update("INSERT INTO listing(id,user_id,version,status,data,result) VALUES (?,?,7,'draft',?::jsonb,'{\"body\":\"preserve me\"}'::jsonb)",
        listing, owner.getId(), DATA);
    jdbc.update("""
        INSERT INTO photo(id,listing_id,s3_key,thumbnail_s3_key,file_name,mime_type,size_bytes,
          status,quality,quality_reason,scene,improvement_type,edit_instruction)
        VALUES (?, ?, ?, ?, 'room.png', 'image/png', 123, 'ready', 'needs_fix', 'messy', 'living room',
          'clutter', 'Убрать коробку справа.')
        """, photo, listing, originalKey, thumbnailKey);
    for (int i = 1; i < 20; i++) {
      UUID filler = UUID.randomUUID();
      jdbc.update("INSERT INTO photo(id,listing_id,s3_key,file_name,mime_type,size_bytes,status) "
              + "VALUES (?,?,?,?,'image/png',10,'processing')",
          filler, listing, "orig/untouched-" + filler + ".png", "untouched-" + i + ".png");
    }
    Files.createDirectories(PHOTO_DIR.resolve("orig"));
    Files.createDirectories(PHOTO_DIR.resolve("thumb"));
    Files.write(PHOTO_DIR.resolve(originalKey), png(0x44));
    Files.write(PHOTO_DIR.resolve(thumbnailKey), png(0x33));
    when(correctionClient.isConfigured()).thenReturn(true);
    when(correctionExecutor.submit(any(Runnable.class))).thenAnswer(call -> { correctionTasks.add(call.getArgument(0)); return null; });
    when(aiExecutor.submit(any(Runnable.class))).thenAnswer(call -> { analysisTasks.add(call.getArgument(0)); return null; });
    when(correctionClient.edit(any(), anyString(), anyString())).thenReturn(new PhotoCorrectionClient.CorrectedImage(png(0x66)));
    when(analysisClient.analyze(any(), anyString())).thenReturn(new PhotoAnalysisClient.PhotoAnalysis(3,
        "Чистый кадр", "living room", "Комната", List.of()));
  }

  @Test
  void applyArchivesSourceReplacesInPlaceAndPreservesListingResult() throws Exception {
    UUID correction = start();
    assertThat(correctionTasks).hasSize(1);
    correctionTasks.removeFirst().run();
    String base = "/v1/listings/" + listing + "/photos/" + photo + "/corrections/" + correction;
    mvc.perform(get("/v1/listings/" + listing).cookie(cookie()))
        .andExpect(status().isOk()).andExpect(jsonPath("$.photoCorrection.status").value("ready"));
    when(correctionClient.isConfigured()).thenReturn(false);
    var outsider = auth.register("corr.apply.other." + UUID.randomUUID().toString().substring(0, 8), "long-password-12");
    mvc.perform(post(base + "/apply").cookie(new Cookie("session", outsider.token()))
            .header("Origin", "http://localhost:8088").contentType("application/json")
            .content("{\"expectedVersion\":7}"))
        .andExpect(status().isNotFound());
    assertThat(jdbc.queryForObject("SELECT version FROM listing WHERE id=?", Integer.class, listing)).isEqualTo(7);

    String beforeUpdated = jdbc.queryForObject("SELECT updated_at::text FROM listing WHERE id=?", String.class, listing);
    mvc.perform(post(base + "/apply").cookie(cookie()).contentType("application/json")
            .header("Origin", "http://localhost:8088").content("{\"expectedVersion\":7}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value(8))
        .andExpect(jsonPath("$.status").value("draft"))
        .andExpect(jsonPath("$.result.body").value("preserve me"))
        .andExpect(jsonPath("$.photoCorrection").value(org.hamcrest.Matchers.nullValue()))
        .andExpect(jsonPath("$.photoCorrectionRevision").value(2))
        .andExpect(jsonPath("$.photos.length()").value(20));

    List<PhotoRow> photos = jdbc.query("SELECT id, s3_key, thumbnail_s3_key, archive_for_id, sort_order, status FROM photo WHERE listing_id=? ORDER BY sort_order",
        (ResultSet rs, int row) -> new PhotoRow(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getObject(4, UUID.class), rs.getInt(5), rs.getString(6)), listing);
    assertThat(photos).hasSize(21);
    PhotoRow archived = photos.stream().filter(p -> p.archiveFor != null).findFirst().orElseThrow();
    PhotoRow active = photos.stream().filter(p -> p.archiveFor == null).findFirst().orElseThrow();
    assertThat(archived.id).isEqualTo(photo);
    assertThat(active.id).isNotEqualTo(photo);
    assertThat(archived.archiveFor).isEqualTo(active.id);
    assertThat(active.sortOrder).isEqualTo(archived.sortOrder);
    assertThat(active.status).isEqualTo("processing");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM photo WHERE listing_id=? AND archive_for_id IS NULL",
        Integer.class, listing)).isEqualTo(20);
    assertThat(Files.readAllBytes(PHOTO_DIR.resolve(originalKey))).containsExactly(png(0x44));
    assertThat(Files.exists(PHOTO_DIR.resolve(archived.key))).isTrue();
    assertThat(Files.exists(PHOTO_DIR.resolve(archived.thumbnail))).isTrue();
    assertThat(Files.readAllBytes(PHOTO_DIR.resolve(active.key))).containsExactly(png(0x66));
    assertThat(Files.exists(PHOTO_DIR.resolve(active.thumbnail))).isTrue();
    assertThat(analysisTasks).hasSize(1);
    analysisTasks.removeFirst().run();
    assertThat(jdbc.queryForObject("SELECT status FROM photo WHERE id=?", String.class, active.id)).isEqualTo("ready");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM photo_correction WHERE id=? AND status='failed' AND error_code='PHOTO_CORRECTION_APPLIED'", Integer.class, correction)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT photo_correction_revision FROM listing WHERE id=?", Long.class, listing)).isEqualTo(2L);
    assertThat(jdbc.queryForObject("SELECT version FROM listing WHERE id=?", Integer.class, listing)).isEqualTo(8);
    assertThat(jdbc.queryForObject("SELECT result->>'body' FROM listing WHERE id=?", String.class, listing)).isEqualTo("preserve me");
    assertThat(jdbc.queryForObject("SELECT updated_at::text FROM listing WHERE id=?", String.class, listing)).isNotEqualTo(beforeUpdated);
  }

  @Test
  void discardAndNonOwnerDoNotMutateListingAndUnknownInputIsRejected() throws Exception {
    UUID correction = start();
    var outsider = auth.register("corr.other." + UUID.randomUUID().toString().substring(0, 8), "long-password-12");
    String base = "/v1/listings/" + listing + "/photos/" + photo + "/corrections/" + correction;
    mvc.perform(delete(base).cookie(cookie()).param("expectedVersion", "7"))
        .andExpect(status().isForbidden());
    mvc.perform(delete(base).cookie(new Cookie("session", outsider.token())).param("expectedVersion", "7")
            .header("Origin", "http://localhost:8088"))
        .andExpect(status().isNotFound());
    mvc.perform(post("/v1/listings/" + listing + "/photos/" + photo + "/corrections")
            .cookie(cookie()).header("Origin", "http://localhost:8088").contentType("application/json")
            .content("{\"expectedVersion\":7,\"expectedCorrectionRevision\":1,\"improvementType\":\"clutter\",\"correctionId\":\"" + UUID.randomUUID() + "\",\"extra\":true}"))
        .andExpect(status().isBadRequest());
    String updated = jdbc.queryForObject("SELECT updated_at::text FROM listing WHERE id=?", String.class, listing);
    mvc.perform(delete(base).cookie(cookie()).param("expectedVersion", "7")
            .header("Origin", "http://localhost:8088"))
        .andExpect(status().isOk()).andExpect(jsonPath("$.photoCorrection").value(org.hamcrest.Matchers.nullValue()))
        .andExpect(jsonPath("$.photoCorrectionRevision").value(2));
    assertThat(jdbc.queryForObject("SELECT version FROM listing WHERE id=?", Integer.class, listing)).isEqualTo(7);
    assertThat(jdbc.queryForObject("SELECT updated_at::text FROM listing WHERE id=?", String.class, listing)).isEqualTo(updated);
  }

  @Test
  void unconfiguredProviderHidesIdleMarkerAndStillHidesForeignListingBeforeConfigCheck() throws Exception {
    when(correctionClient.isConfigured()).thenReturn(false);
    mvc.perform(get("/v1/listings/" + listing).cookie(cookie()))
        .andExpect(status().isOk()).andExpect(jsonPath("$.photoCorrectionRevision").doesNotExist())
        .andExpect(jsonPath("$.photoCorrection").doesNotExist());
    var outsider = auth.register("corr.unconfigured." + UUID.randomUUID().toString().substring(0, 8), "long-password-12");
    String url = "/v1/listings/" + listing + "/photos/" + photo + "/corrections";
    String body = "{\"expectedVersion\":7,\"expectedCorrectionRevision\":0,\"improvementType\":\"clutter\",\"correctionId\":\"" + UUID.randomUUID() + "\"}";
    mvc.perform(post(url).cookie(new Cookie("session", outsider.token())).header("Origin", "http://localhost:8088")
            .contentType("application/json").content(body))
        .andExpect(status().isNotFound());
    mvc.perform(post(url).cookie(cookie()).header("Origin", "http://localhost:8088")
            .contentType("application/json").content(body))
        .andExpect(status().isServiceUnavailable());
    mvc.perform(post(url).cookie(cookie()).header("Origin", "https://attacker.example")
            .contentType("application/json").content(body))
        .andExpect(status().isForbidden());
    String overflow = body.replace("\"expectedVersion\":7", "\"expectedVersion\":2147483648");
    mvc.perform(post(url).cookie(cookie()).header("Origin", "http://localhost:8088")
            .contentType("application/json").content(overflow))
        .andExpect(status().isBadRequest());
    String invalidUuid = body.replaceFirst("\\\"correctionId\\\":\\\"[^\\\"]+\\\"", "\\\"correctionId\\\":\\\"1-2-3-4-5\\\"");
    mvc.perform(post(url).cookie(cookie()).header("Origin", "http://localhost:8088")
            .contentType("application/json").content(invalidUuid))
        .andExpect(status().isBadRequest());
    assertThat(jdbc.queryForObject("SELECT photo_correction_revision FROM listing WHERE id=?", Long.class, listing)).isZero();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM photo_correction WHERE listing_id=?", Integer.class, listing)).isZero();
  }

  private UUID start() throws Exception {
    UUID id = UUID.randomUUID();
    mvc.perform(get("/v1/listings/" + listing).cookie(cookie()))
        .andExpect(status().isOk()).andExpect(jsonPath("$.photoCorrectionRevision").value(0))
        .andExpect(jsonPath("$.photoCorrection").value(org.hamcrest.Matchers.nullValue()));
    mvc.perform(post("/v1/listings/" + listing + "/photos/" + photo + "/corrections")
            .cookie(cookie()).header("Origin", "http://localhost:8088").contentType("application/json")
            .content("{\"expectedVersion\":7,\"expectedCorrectionRevision\":0,\"improvementType\":\"clutter\",\"correctionId\":\"" + id + "\"}"))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.photoCorrectionRevision").value(1))
        .andExpect(jsonPath("$.photoCorrection.id").value(id.toString()))
        .andExpect(jsonPath("$.photoCorrection.status").value("processing"));
    return id;
  }

  private Cookie cookie() { return new Cookie("session", token); }
  private static byte[] png(int value) throws Exception {
    BufferedImage image = new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB);
    for (int y=0;y<4;y++) for (int x=0;x<4;x++) image.setRGB(x,y,(value<<16)|(value<<8)|value);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    javax.imageio.ImageIO.write(image, "png", out); return out.toByteArray();
  }
  private record PhotoRow(UUID id, String key, String thumbnail, UUID archiveFor, int sortOrder, String status) { }
}
