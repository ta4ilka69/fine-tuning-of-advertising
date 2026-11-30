package com.adtune.backend.channel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.adtune.backend.ai.AdGenerationClient;
import com.adtune.backend.ai.AdGenerationRequest;
import com.adtune.backend.ai.AdGenerationResult;
import com.adtune.backend.auth.AuthService;
import com.adtune.backend.db.AppUser;
import com.adtune.backend.db.ChannelRepository;
import com.adtune.backend.db.Listing;
import com.adtune.backend.db.ListingRepository;
import com.adtune.backend.db.Photo;
import com.adtune.backend.db.PhotoQuality;
import com.adtune.backend.db.PhotoRepository;
import com.adtune.backend.generation.GenerationService;
import com.adtune.backend.support.IsolatedPostgres;
import com.adtune.backend.web.ApiProblem;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.Cookie;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** Real admin API and durable version/history behavior used by the publication CLI. */
@SpringBootTest(properties = "adtune.ai-tasks.async=false")
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "DB_TEST_URL", matches = ".+")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ChannelPromptPublicationIntegrationTest {

  private static final IsolatedPostgres DATABASE = new IsolatedPostgres();
  private static final ObjectMapper JSON = new ObjectMapper();
  @DynamicPropertySource static void database(DynamicPropertyRegistry properties) {
    properties.add("spring.datasource.url", DATABASE::url);
  }
  @AfterAll static void dropDatabase() throws Exception { DATABASE.close(); }

  @Autowired MockMvc mvc;
  @Autowired JdbcTemplate jdbc;
  @Autowired ChannelService service;
  @Autowired ChannelRepository channels;
  @Autowired ListingRepository listings;
  @Autowired PhotoRepository photos;
  @Autowired GenerationService generation;
  @Autowired AuthService auth;
  @MockitoBean AdGenerationClient model;
  @MockitoBean(answers = org.mockito.Answers.CALLS_REAL_METHODS) TaskScheduler scheduler;
  private AppUser user;
  private Cookie session;

  @BeforeEach void adminSession() {
    var registered = auth.register("publisher." + UUID.randomUUID().toString().substring(0, 8), "test-password-123");
    user = registered.user();
    jdbc.update("UPDATE users SET role='admin' WHERE id=?", user.getId());
    session = new Cookie("session", registered.token());
  }

  @Test void readingReviewSnapshotsPerformsNoWrites() throws Exception {
    create(false, 73, null);
    Map<String, List<String>> before = snapshot();

    mvc.perform(get("/v1/admin/channels").cookie(session))
        .andExpect(status().isOk()).andExpect(jsonPath("$.items").isArray());
    mvc.perform(get("/v1/admin/channels").cookie(session)).andExpect(status().isOk());

    assertThat(snapshot()).isEqualTo(before);
  }

  @Test void publicationAppendsVersionWhilePreservingCustomMetadataAndOldHistory() throws Exception {
    var before = create(false, 73, null);
    UUID oldId = channels.findById(before.id()).orElseThrow().getCurrentVersionId();
    String oldRow = versionRow(oldId);
    JsonNode after = publish(before, "Новый промпт для теста.");

    assertThat(after.path("number").asInt()).isEqualTo(2);
    assertThat(after.path("name").asText()).isEqualTo(before.name());
    assertThat(after.path("description").asText()).isEqualTo(before.description());
    assertThat(after.path("isActive").asBoolean()).isFalse();
    assertThat(after.path("limits").path("titleLimit").asInt()).isEqualTo(73);
    assertThat(after.path("limits").path("textLimit").isNull()).isTrue();
    assertThat(versionRow(oldId)).isEqualTo(oldRow);
    assertThat(channels.findById(before.id()).orElseThrow().getCurrentVersionId()).isNotEqualTo(oldId);
    assertThat(versionCount(before.id())).isEqualTo(2);
  }

  @Test void stalePublicationReturnsConflictWithoutAddingHistoryOrChangingCurrentVersion() throws Exception {
    var reviewed = create(true, null, 2301);
    publish(reviewed, "Изменение другого администратора.");
    Map<String, List<String>> before = snapshot();

    mvc.perform(put("/v1/admin/channels/{id}", reviewed.id()).cookie(session)
            .header("Origin", "http://localhost:8088").contentType(MediaType.APPLICATION_JSON)
            .content(payload(reviewed, "Устаревший план.").toString()))
        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));

    assertThat(snapshot()).isEqualTo(before);
    assertThat(versionCount(reviewed.id())).isEqualTo(2);
  }

  @Test void concurrentPublicationsWithSameExpectedNumberCreateOnlyOneVersion() throws Exception {
    var before = create(true, 137, 2700);
    CountDownLatch start = new CountDownLatch(1);
    try (var workers = Executors.newFixedThreadPool(2)) {
      var first = workers.submit(() -> { start.await(); return updateOutcome(before, "Первый новый промпт."); });
      var second = workers.submit(() -> { start.await(); return updateOutcome(before, "Второй новый промпт."); });
      start.countDown();
      assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder("updated", "VERSION_CONFLICT");
    }
    assertThat(versionCount(before.id())).isEqualTo(2);
  }

  @Test void publicationKeepsOldResultAndNewGenerationUsesPublishedVersionAndLimits() throws Exception {
    var channel = create(true, 73, 2301);
    UUID oldVersion = channels.findById(channel.id()).orElseThrow().getCurrentVersionId();
    AtomicReference<AdGenerationRequest> captured = new AtomicReference<>();
    when(model.generate(any())).thenAnswer(call -> {
      AdGenerationRequest request = call.getArgument(0);
      captured.set(request);
      var selected = request.channels().getFirst();
      return new AdGenerationResult(0, List.of(), List.of(),
          List.of(new AdGenerationResult.ChannelOutcome(selected.channelId(),
              List.of("Студия 25 м²"), "Описание объекта.", 83,
              List.of(new AdGenerationResult.Reason(true, "Есть параметры"),
                  new AdGenerationResult.Reason(true, "Есть фотографии"),
                  new AdGenerationResult.Reason(false, "Нужно уточнение")),
              List.of("Добавить сведения"), List.of(true),
              new AdGenerationResult.PhotoPlan(List.of(new AdGenerationResult.TopPhoto(
                  request.photos().getFirst().photoId(), "Общий план")), List.of(), List.of()))));
    });
    Listing oldListing = listingWithReadyPhoto();
    generation.start(user, oldListing.getId(), 1, List.of(channel.id()));
    JsonNode oldResult = listings.findById(oldListing.getId()).orElseThrow().getResult();
    assertThat(oldResult.path("channels").get(0).path("channelVersionId").asText()).isEqualTo(oldVersion.toString());

    publish(channel, "Новый предметный промпт без сведений из фотографий.");
    UUID newVersion = channels.findById(channel.id()).orElseThrow().getCurrentVersionId();
    assertThat(listings.findById(oldListing.getId()).orElseThrow().getResult()).isEqualTo(oldResult);
    Listing newListing = listingWithReadyPhoto();
    generation.start(user, newListing.getId(), 1, List.of(channel.id()));

    assertThat(captured.get().channels().getFirst().channelId()).isEqualTo(newVersion.toString());
    assertThat(captured.get().channels().getFirst().instruction()).contains("Новый предметный промпт");
    assertThat(captured.get().channels().getFirst().titleLimit()).isEqualTo(73);
    assertThat(captured.get().channels().getFirst().textLimit()).isEqualTo(2301);
    JsonNode newResult = listings.findById(newListing.getId()).orElseThrow().getResult();
    assertThat(newResult.path("channels").get(0).path("channelVersionId").asText()).isEqualTo(newVersion.toString());
    assertThat(listings.findById(oldListing.getId()).orElseThrow().getResult()).isEqualTo(oldResult);
  }

  private ChannelService.AdminView create(boolean active, Integer title, Integer text) {
    return service.create(new ChannelInput("Тест " + UUID.randomUUID(), "Особое описание площадки",
        "Авторский старый промпт.", List.of("Старое правило"), active, title, text, null));
  }
  private ObjectNode payload(ChannelService.AdminView before, String instruction) {
    ObjectNode body = JSON.valueToTree(before);
    body.remove(List.of("id", "number"));
    body.put("expectedNumber", before.number());
    body.put("instruction", instruction);
    body.putArray("checklist").add("Новое правило");
    return body;
  }
  private JsonNode publish(ChannelService.AdminView before, String instruction) throws Exception {
    var result = mvc.perform(put("/v1/admin/channels/{id}", before.id()).cookie(session)
            .header("Origin", "http://localhost:8088").contentType(MediaType.APPLICATION_JSON)
            .content(payload(before, instruction).toString()))
        .andExpect(status().isOk()).andReturn();
    return JSON.readTree(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
  }
  private String updateOutcome(ChannelService.AdminView before, String instruction) {
    try {
      service.update(before.id(), ChannelInput.parse(payload(before, instruction), true));
      return "updated";
    } catch (ApiProblem e) { return e.code(); }
  }
  private int versionCount(UUID channel) {
    return jdbc.queryForObject("SELECT count(*) FROM channel_version WHERE channel_id=?", Integer.class, channel);
  }
  private String versionRow(UUID id) {
    return jdbc.queryForObject("SELECT to_jsonb(v)::text FROM channel_version v WHERE id=?", String.class, id);
  }
  private Map<String, List<String>> snapshot() {
    Map<String, List<String>> result = new LinkedHashMap<>();
    for (String table : List.of("users", "session", "channel", "channel_version", "listing", "photo", "file_cleanup")) {
      result.put(table, jdbc.queryForList("SELECT to_jsonb(t)::text FROM public.\"" + table
          + "\" t ORDER BY to_jsonb(t)::text", String.class));
    }
    return result;
  }
  private Listing listingWithReadyPhoto() throws Exception {
    Listing listing = listings.save(Listing.newDraft(user.getId(), JSON.readTree("""
        {"deal":{"type":"sale","price":6200000},"object":{"type":"flat","roomsCount":0,"totalArea":25},
        "location":{"address":"Санкт-Петербург, ул. Тестовая, 17"},"extra":"Мебель остаётся"}
        """)));
    Photo photo = Photo.uploaded(listing.getId(), "orig/" + UUID.randomUUID() + ".png", "flat.png", "image/png", 42);
    photo.markReady("thumb/" + photo.getId() + ".jpg", PhotoQuality.good, "Чётко", "Кухня", "Общий план кухни", null, null);
    photos.save(photo);
    return listing;
  }
}
