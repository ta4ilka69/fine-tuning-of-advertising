package com.adtune.backend.generation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.adtune.backend.ai.AdGenerationClient;
import com.adtune.backend.ai.AdGenerationResult;
import com.adtune.backend.ai.PhotoAnalysisClient;
import com.adtune.backend.db.ChannelRepository;
import com.adtune.backend.db.ChannelVersionRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

/** Real PostgreSQL persistence coverage for channel-local recommendations and legacy result reads. */
@SpringBootTest(properties = {
    "spring.datasource.url=${DB_TEST_URL}",
    "photo.dir=build/test-photos",
    "adtune.ai-tasks.async=false"})
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "DB_TEST_URL", matches = ".+")
@Transactional
class ChannelRecommendationsIntegrationTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String ORIGIN = "http://localhost:8088";

  @Autowired private MockMvc mockMvc;
  @Autowired private ChannelRepository channels;
  @Autowired private ChannelVersionRepository channelVersions;
  @Autowired private JdbcTemplate jdbc;

  @MockitoBean private AdGenerationClient generationClient;
  @MockitoBean private PhotoAnalysisClient analysisClient;

  @Test
  void storesIndependentAssessmentsSnapshotsPhotosAndPreservesPreviousResultOnInvalidRun()
      throws Exception {
    when(analysisClient.analyze(any(), any())).thenReturn(
        new PhotoAnalysisClient.PhotoAnalysis(3, "Комната", "Комната",
            "Светлая комната", List.of()));
    String cookie = register("channel-assessments");
    String listingId = createListing(cookie);
    String photoId = uploadPhoto(cookie, listingId);
    String avito = channels.findByName("Авито").orElseThrow().getId().toString();
    String cian = channels.findByName("ЦИАН").orElseThrow().getId().toString();

    when(generationClient.generate(any())).thenReturn(new AdGenerationResult(0, List.of(), List.of(),
        List.of(outcome(channelVersion("Авито"), 81, "Есть цена", "Текст подробный",
                List.of(true, false, true, true, false), photoId),
            outcome(channelVersion("ЦИАН"), 42, "Не хватает площади", "Добавьте площадь",
                List.of(false, true, false, true), null))));

    JsonNode first = generate(cookie, listingId, 2, avito, cian);
    assertThat(first.path("status").asText()).isEqualTo("ready");
    assertThat(first.path("result").path("assessmentVersion").asInt()).isEqualTo(2);
    assertThat(first.path("result").has("score")).isFalse();
    JsonNode avitoResult = byVersion(first.path("result").path("channels"), channelVersion("Авито"));
    JsonNode cianResult = byVersion(first.path("result").path("channels"), channelVersion("ЦИАН"));
    assertThat(avitoResult.path("score").asInt()).isEqualTo(81);
    assertThat(cianResult.path("score").asInt()).isEqualTo(42);
    assertThat(avitoResult.path("scoreReason").asText()).isEqualTo("Есть цена");
    assertThat(cianResult.path("scoreReason").asText()).isEqualTo("Не хватает площади");
    assertThat(avitoResult.path("why").get(0).path("text").asText())
        .isNotEqualTo(cianResult.path("why").get(0).path("text").asText());
    assertThat(avitoResult.path("howToImprove").get(0).asText()).isEqualTo("Текст подробный");
    assertThat(cianResult.path("howToImprove").get(0).asText()).isEqualTo("Добавьте площадь");
    assertThat(avitoResult.path("checklistResults").get(0).path("rule").asText())
        .isEqualTo(checklist("Авито").get(0));
    assertThat(cianResult.path("checklistResults").get(0).path("rule").asText())
        .isEqualTo(checklist("ЦИАН").get(0));
    assertThat(avitoResult.path("photos").path("top").get(0).path("photo_id").asText())
        .isEqualTo(photoId);
    assertThat(cianResult.path("photos").path("top")).isEmpty();
    assertThat(avitoResult.path("checklist").get(0).asBoolean()).isTrue();
    assertThat(cianResult.path("checklist").get(0).asBoolean()).isFalse();

    // A malformed assessment must fail the run without replacing the prior persisted result.
    when(generationClient.generate(any())).thenReturn(new AdGenerationResult(0, List.of(), List.of(),
        List.of(new AdGenerationResult.ChannelOutcome(channelVersion("Авито"), List.of("Заголовок"),
            "Текст", null, List.of(), List.of(), List.of(true, false),
            new AdGenerationResult.PhotoPlan(List.of(), List.of(), List.of())),
            outcome(channelVersion("ЦИАН"), 42, "причина один", "Текст",
                List.of(true, true, true, true), null))));
    JsonNode failed = generate(cookie, listingId, 2, avito, cian);
    assertThat(failed.path("status").asText()).isEqualTo("failed");
    JsonNode reread = readListing(cookie, listingId);
    assertThat(reread.path("hasResult").asBoolean()).isTrue();
    assertThat(reread.path("result")).isEqualTo(first.path("result"));

    // Old stored result JSON remains readable and is returned without migration or rewrite.
    String legacy = """
        {"score":72,"why":[{"plus":true,"text":"legacy"}],"channels":[
          {"channelVersionId":"%s","channel":{"id":"%s","name":"Авито"},
           "title":"Old title","text":"Old body","score":72,
           "scoreReason":"Legacy reason","photoIds":[],"checklist":[true]}]}
        """.formatted(channelVersion("Авито"), channels.findByName("Авито").orElseThrow().getId());
    jdbc.update("UPDATE listing SET result = ?::jsonb WHERE id = ?::uuid", legacy, listingId);
    JsonNode legacyBefore = JSON.readTree(legacy);
    JsonNode legacyRead = readListing(cookie, listingId).path("result");
    assertThat(legacyRead).isEqualTo(legacyBefore);
    String legacyAfter = jdbc.queryForObject("SELECT result::text FROM listing WHERE id = ?::uuid",
        String.class, listingId);
    assertThat(JSON.readTree(legacyAfter)).isEqualTo(legacyBefore);
  }

  private AdGenerationResult.ChannelOutcome outcome(String version, int score, String reason,
      String advice, List<Boolean> passed, String photoId) {
    var reasons = List.of(new AdGenerationResult.Reason(true, reason),
        new AdGenerationResult.Reason(true, "Факт подтверждён"),
        new AdGenerationResult.Reason(false, "Есть что уточнить"));
    var photos = photoId == null
        ? new AdGenerationResult.PhotoPlan(List.of(), List.of(), List.of())
        : new AdGenerationResult.PhotoPlan(
            List.of(new AdGenerationResult.TopPhoto(photoId, "Светлый кадр")), List.of(), List.of());
    return new AdGenerationResult.ChannelOutcome(version, List.of("Квартира у метро"),
        "Текст объявления", score, reasons, List.of(advice), passed, photos);
  }

  private JsonNode generate(String cookie, String listing, int version, String... channelIds)
      throws Exception {
    String ids = java.util.Arrays.stream(channelIds)
        .map(id -> "\"" + id + "\"").collect(java.util.stream.Collectors.joining(","));
    MvcResult result = mockMvc.perform(post("/v1/listings/{id}/generations", listing)
            .header("Origin", ORIGIN).cookie(new Cookie("session", cookie))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"expectedVersion\":" + version + ",\"channelIds\":[" + ids + "]}"))
        .andExpect(status().isAccepted()).andReturn();
    return JSON.readTree(utf8(result));
  }

  private JsonNode readListing(String cookie, String listing) throws Exception {
    return JSON.readTree(utf8(mockMvc.perform(get("/v1/listings/{id}", listing)
        .cookie(new Cookie("session", cookie))).andExpect(status().isOk()).andReturn()));
  }

  private String register(String login) throws Exception {
    MvcResult result = mockMvc.perform(post("/v1/auth/register").contentType(MediaType.APPLICATION_JSON)
        .content("{\"login\":\"" + login + "\",\"password\":\"long-password-12\"}"))
        .andExpect(status().isCreated()).andReturn();
    return result.getResponse().getHeader("Set-Cookie").split(";")[0].split("=")[1];
  }

  private String createListing(String cookie) throws Exception {
    MvcResult result = mockMvc.perform(post("/v1/listings").cookie(new Cookie("session", cookie))
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"data\":{\"deal\":{\"type\":\"sale\",\"price\":14500000},"
            + "\"object\":{\"type\":\"flat\",\"roomsCount\":2,\"totalArea\":54},"
            + "\"location\":{\"address\":\"Москва, ул. Тестовая, 12\"}}}"))
        .andExpect(status().isCreated()).andReturn();
    return JSON.readTree(utf8(result)).path("id").asText();
  }

  private String uploadPhoto(String cookie, String listingId) throws Exception {
    var image = new java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_RGB);
    var out = new java.io.ByteArrayOutputStream();
    javax.imageio.ImageIO.write(image, "png", out);
    MvcResult result = mockMvc.perform(multipart("/v1/listings/{id}/photos", listingId)
        .file(new MockMultipartFile("file", "flat.png", "image/png", out.toByteArray()))
        .param("expectedVersion", "1").cookie(new Cookie("session", cookie)))
        .andExpect(status().isCreated()).andReturn();
    return JSON.readTree(utf8(result)).path("photo").path("id").asText();
  }

  private String channelVersion(String name) {
    var channel = channels.findByName(name).orElseThrow();
    return channel.getCurrentVersionId().toString();
  }

  private List<String> checklist(String name) {
    var channel = channels.findByName(name).orElseThrow();
    return channelVersions.findById(channel.getCurrentVersionId()).orElseThrow().getChecklist();
  }

  private static JsonNode byVersion(JsonNode channels, String version) {
    for (JsonNode channel : channels) {
      if (version.equals(channel.path("channelVersionId").asText())) return channel;
    }
    throw new AssertionError("Missing channel version " + version);
  }

  private static String utf8(MvcResult result) throws Exception {
    return result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
  }
}
