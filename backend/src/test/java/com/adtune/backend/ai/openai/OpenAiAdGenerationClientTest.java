package com.adtune.backend.ai.openai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.adtune.backend.ai.AdGenerationRequest;
import com.adtune.backend.ai.AdGenerationResult;
import com.adtune.backend.ai.AiClientException;
import com.adtune.backend.ai.ChannelAiInput;
import com.adtune.backend.ai.DefaultSystemPromptBuilder;
import com.adtune.backend.ai.PhotoAiInput;
import com.adtune.backend.config.AiProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class OpenAiAdGenerationClientTest {

  private static final String BASE_URL = "https://api.test/v1";

  private final ObjectMapper plainMapper = new ObjectMapper();
  private final ObjectMapper wireMapper = OpenAiAdGenerationClient.wireMapper();

  private RestClient.Builder restClientBuilder;
  private MockRestServiceServer server;
  private OpenAiAdGenerationClient client;

  @BeforeEach
  void setUp() {
    AiProperties.OpenAi settings = new AiProperties.OpenAi(BASE_URL, "test-key",
        new AiProperties.OpenAi.Model("gpt-test", "low"), new AiProperties.OpenAi.Model("gpt-test", null));
    // Сначала общий конфиг (base url, конвертеры, таймаут), затем мок-сервер:
    // bindTo подменяет request factory билдера и должен остаться последним.
    restClientBuilder = OpenAiAdGenerationClient.configureRestClient(
        RestClient.builder(), BASE_URL, settings.apiKey(), Duration.ofSeconds(5), wireMapper);
    server = MockRestServiceServer.bindTo(restClientBuilder).build();
    client = new OpenAiAdGenerationClient(
        restClientBuilder.build(), settings, new DefaultSystemPromptBuilder(), wireMapper);
  }

  private AdGenerationRequest sampleRequest() throws Exception {
    return new AdGenerationRequest(
        plainMapper.readTree("""
            {"deal": "sale", "price": 14500000, "rooms": 2}
            """),
        List.of(new PhotoAiInput("1", "Гостиная"), new PhotoAiInput("2", "Кухня")),
        List.of(new ChannelAiInput("avito", "Авито", "Деловой стиль.",
            List.of("Указана цена"), 50, null)),
        null);
  }

  /** Ответ с реалистичным набором полей Chat Completions, включая неизвестные клиенту. */
  private String chatResponseWithContent(String content) throws Exception {
    var message = plainMapper.createObjectNode();
    message.put("role", "assistant");
    message.put("content", content);
    message.putNull("refusal");
    message.putArray("annotations");
    var choice = plainMapper.createObjectNode();
    choice.put("index", 0);
    choice.set("message", message);
    choice.putNull("logprobs");
    choice.put("finish_reason", "stop");
    var usage = plainMapper.createObjectNode();
    usage.put("prompt_tokens", 1500);
    usage.put("completion_tokens", 400);
    usage.put("total_tokens", 1900);
    usage.putObject("prompt_tokens_details").put("cached_tokens", 0);
    usage.putObject("completion_tokens_details").put("reasoning_tokens", 0);
    var root = plainMapper.createObjectNode();
    root.put("id", "chatcmpl-test123");
    root.put("object", "chat.completion");
    root.put("created", 1760000000);
    root.put("model", "gpt-test");
    root.set("choices", plainMapper.createArrayNode().add(choice));
    root.set("usage", usage);
    root.put("service_tier", "default");
    root.put("system_fingerprint", "fp_test");
    return plainMapper.writeValueAsString(root);
  }

  @Test
  void sendsStructuredRequestAndParsesResult() throws Exception {
    String modelContent = """
        {
          "channels": [
            {
              "channel_id": "avito",
              "titles": ["Двушка 54 м² в кирпичном доме", "Квартира у метро"],
              "text": "Продаётся двухкомнатная квартира…",
              "score": 74,
              "why": [
                {"plus": true, "text": "Указана площадь"},
                {"plus": true, "text": "Есть описание дома"},
                {"plus": false, "text": "Нет фото санузла"}
              ],
              "how_to_improve": ["Добавьте фото санузла"],
              "checklist": [true, true, true, true, true],
              "photos": {
                "top": [{"photo_id": "1", "why": "Самая светлая комната"}],
                "rest": ["2"],
                "excluded": []
              }
            }
          ]
        }
        """;

    server.expect(requestTo(BASE_URL + "/chat/completions"))
        .andExpect(method(HttpMethod.POST))
        .andExpect(jsonPath("$.model").value("gpt-test"))
        .andExpect(jsonPath("$.reasoning_effort").value("low"))
        .andExpect(jsonPath("$.messages[0].role").value("system"))
        .andExpect(jsonPath("$.messages[1].role").value("user"))
        .andExpect(jsonPath("$.response_format.type").value("json_schema"))
        .andExpect(jsonPath("$.response_format.json_schema.strict").value(true))
        .andExpect(jsonPath("$.response_format.json_schema.schema.required[0]").value("channels"))
        .andRespond(withSuccess(chatResponseWithContent(modelContent), MediaType.APPLICATION_JSON));

    AdGenerationResult result = client.generate(sampleRequest());

    assertThat(result.channels()).hasSize(1);
    assertThat(result.channels()).hasSize(1);
    AdGenerationResult.ChannelOutcome outcome = result.channels().get(0);
    assertThat(outcome.channelId()).isEqualTo("avito");
    assertThat(outcome.score()).isEqualTo(74);
    assertThat(outcome.why()).hasSize(3);
    assertThat(outcome.howToImprove()).containsExactly("Добавьте фото санузла");
    assertThat(outcome.titles()).hasSize(2);
    assertThat(outcome.checklist()).hasSize(5);
    assertThat(outcome.photos().top()).extracting(AdGenerationResult.TopPhoto::photoId)
        .containsExactly("1");
    assertThat(outcome.photos().rest()).containsExactly("2");

    server.verify();
  }

  @Test
  void mapsHttpErrorToAiClientException() throws Exception {
    server.expect(requestTo(BASE_URL + "/chat/completions"))
        .andRespond(withServerError());

    assertThatThrownBy(() -> client.generate(sampleRequest()))
        .isInstanceOf(AiClientException.class)
        .hasMessageContaining("HTTP 500");
    server.verify();
  }

  @ParameterizedTest
  @CsvSource(value = {"73,2301", "13,1100", "NULL,NULL"}, nullValues = "NULL")
  void wireKeepsFactSourcesSeparateAndCarriesActualChannelLimits(Integer titleLimit,
      Integer textLimit) throws Exception {
    String photoOnly = "ФОТО_ТОЛЬКО_487: антресоль над входом";
    String agentAccent = "АКЦЕНТ_АГЕНТА_943: дизайнерская мебель остаётся";
    String extraAgent = "УКАЗАНИЕ_АГЕНТА_517: подчеркни комплектацию мебелью";
    var params = plainMapper.readTree("""
        {"deal":{"type":"sale","price":6200000},
         "object":{"type":"flat","roomsCount":0,"totalArea":25,"isApartments":true},
         "location":{"address":"Санкт-Петербург, ул. Тестовая, 17"}}
        """);
    ((com.fasterxml.jackson.databind.node.ObjectNode) params).put("extra", agentAccent);
    var request = new AdGenerationRequest(params,
        List.of(new PhotoAiInput("f75514a2-7b16-4ce3-b65c-0dd78e317181", photoOnly)),
        List.of(new ChannelAiInput("avito", "Авито", "Один заголовок. Короткие абзацы.",
            List.of("Указана цена"), titleLimit, textLimit)), extraAgent);
    AtomicReference<com.fasterxml.jackson.databind.JsonNode> captured = new AtomicReference<>();
    server.expect(requestTo(BASE_URL + "/chat/completions"))
        .andExpect(httpRequest -> captured.set(plainMapper.readTree(
            ((MockClientHttpRequest) httpRequest).getBodyAsString(StandardCharsets.UTF_8))))
        .andRespond(withSuccess(chatResponseWithContent(minimalResultJson()), MediaType.APPLICATION_JSON));

    client.generate(request);

    var wire = captured.get();
    assertThat(wire.path("messages")).hasSize(2);
    assertThat(wire.path("messages").get(0).path("role").asText()).isEqualTo("system");
    assertThat(wire.path("messages").get(1).path("role").asText()).isEqualTo("user");
    String system = wire.path("messages").get(0).path("content").asText();
    assertThat(system).contains("только параметры объекта", "явно переданные сведения агента",
        "только для выбора, порядка и исключения снимков и оценки фотоматериалов",
        "Не переноси сведения из фото в заголовок и текст", "ровно один заголовок, без альтернатив",
        "не хватает исходных данных, отметь false",
        "переданный title_limit", "text_limit")
        .doesNotContain("и факты из «photos»", "2–3 варианта");
    var userNode = wire.path("messages").get(1).path("content");
    assertThat(userNode.isTextual()).isTrue();
    String user = userNode.asText();
    int photosAt = user.indexOf("Фотографии (только выбор порядка и оценка снимков; photo_id и описание):");
    int channelsAt = user.indexOf("Площадки (channel_id, instruction, checklist, title_limit, text_limit):");
    int extraAt = user.indexOf("Дополнительные указания агента");
    int paramsAt = user.indexOf("Параметры объекта:");
    String reminder = "Заголовок и текст опираются только на параметры и сведения агента; "
        + "фото используй только для выбора порядка и оценки снимков.";
    int reminderAt = user.indexOf(reminder);
    assertThat(photosAt).isPositive();
    assertThat(channelsAt).isGreaterThan(photosAt);
    assertThat(extraAt).isGreaterThan(channelsAt);
    assertThat(paramsAt).isGreaterThan(extraAt);
    assertThat(reminderAt).isGreaterThan(paramsAt);
    assertThat(user).endsWith(reminder);
    String humanizedParams = user.substring(paramsAt, reminderAt);
    assertThat(humanizedParams).contains("Сделка: продажа; цена 6200000 ₽", "квартира", "апартаменты",
        "студия", "общая площадь 25 м²", "Комментарий об объекте: " + agentAccent)
        .doesNotContain(photoOnly, "\"roomsCount\"", "\"isApartments\"", "\"price\"", "\"type\":\"sale\"");
    String photosJson = user.substring(user.indexOf('\n', photosAt) + 1, channelsAt).trim();
    var photos = plainMapper.readTree(photosJson);
    assertThat(photos).hasSize(1);
    assertThat(photos.get(0).path("photo_id").asText()).isEqualTo("f75514a2-7b16-4ce3-b65c-0dd78e317181");
    assertThat(photos.get(0).path("description").asText()).isEqualTo(photoOnly);
    assertThat(photosJson).doesNotContain(agentAccent, extraAgent);
    String channelJson = user.substring(user.indexOf('\n', channelsAt) + 1, extraAt).trim();
    var channel = plainMapper.readTree(channelJson).get(0);
    assertThat(channel.path("title_limit")).isEqualTo(plainMapper.valueToTree(titleLimit));
    assertThat(channel.path("text_limit")).isEqualTo(plainMapper.valueToTree(textLimit));
    assertThat(user.substring(extraAt, paramsAt)).contains(extraAgent).doesNotContain(photoOnly);
    assertThat(user.substring(0, paramsAt)).doesNotContain(agentAccent);
    var response = wire.path("response_format");
    assertThat(response.path("type").asText()).isEqualTo("json_schema");
    assertThat(response.path("json_schema").path("strict").asBoolean()).isTrue();
    var schema = response.path("json_schema").path("schema");
    assertThat(schema.path("additionalProperties").asBoolean()).isFalse();
    var outcome = schema.path("properties").path("channels").path("items");
    assertThat(schema.path("required")).extracting(node -> node.asText()).containsExactly("channels");
    assertThat(outcome.path("required")).extracting(node -> node.asText())
        .contains("score", "why", "how_to_improve", "checklist");
    assertThat(outcome.path("properties").path("titles").path("type").asText()).isEqualTo("array");
    assertThat(outcome.path("properties").path("photos").path("required"))
        .extracting(node -> node.asText()).containsExactly("top", "rest", "excluded");
    server.verify();
  }

  @Test
  void reportsClearErrorWhenBodyIsNotChatCompletionsJson() throws Exception {
    server.expect(requestTo(BASE_URL + "/chat/completions"))
        .andRespond(withSuccess("не JSON вообще", MediaType.APPLICATION_JSON));

    assertThatThrownBy(() -> client.generate(sampleRequest()))
        .isInstanceOf(AiClientException.class)
        .hasMessageContaining("неожиданном формате");
    server.verify();
  }

  @Test
  void reportsClearErrorWhenBodyIsEmpty() throws Exception {
    server.expect(requestTo(BASE_URL + "/chat/completions"))
        .andRespond(withSuccess("", MediaType.APPLICATION_JSON));

    assertThatThrownBy(() -> client.generate(sampleRequest()))
        .isInstanceOf(AiClientException.class)
        .hasMessageContaining("пустой ответ");
    server.verify();
  }

  @Test
  void rejectsBlankApiKeyBeforeRequest() throws Exception {
    AiProperties.OpenAi settings = new AiProperties.OpenAi(BASE_URL, "",
        new AiProperties.OpenAi.Model("gpt-test", null), new AiProperties.OpenAi.Model("gpt-test", null));
    OpenAiAdGenerationClient noKeyClient = new OpenAiAdGenerationClient(
        restClientBuilder.build(), settings, new DefaultSystemPromptBuilder(), wireMapper);

    assertThatThrownBy(() -> noKeyClient.generate(sampleRequest()))
        .isInstanceOf(AiClientException.class)
        .hasMessageContaining("OPENAI_API_KEY");
  }

  @Test
  void omitsReasoningEffortWhenNotConfigured() throws Exception {
    AiProperties.OpenAi settings = new AiProperties.OpenAi(BASE_URL, "test-key",
        new AiProperties.OpenAi.Model("gpt-4o-mini", null), new AiProperties.OpenAi.Model("gpt-test", null));
    OpenAiAdGenerationClient gpt4Client = new OpenAiAdGenerationClient(
        restClientBuilder.build(), settings, new DefaultSystemPromptBuilder(), wireMapper);

    server.expect(requestTo(BASE_URL + "/chat/completions"))
        .andExpect(jsonPath("$.model").value("gpt-4o-mini"))
        .andExpect(jsonPath("$.reasoning_effort").doesNotExist())
        .andRespond(withSuccess(chatResponseWithContent(minimalResultJson()), MediaType.APPLICATION_JSON));

    gpt4Client.generate(sampleRequest());
    server.verify();
  }

  @Test
  void sendsAnyConfiguredReasoningEffortAsIs() throws Exception {
    // Значения зависят от модели: какие принимает модель, решает провайдер, а не бэкенд.
    AiProperties.OpenAi settings = new AiProperties.OpenAi(BASE_URL, "test-key",
        new AiProperties.OpenAi.Model("gpt-test", " None "),
        new AiProperties.OpenAi.Model("gpt-test", null));
    OpenAiAdGenerationClient noneClient = new OpenAiAdGenerationClient(
        restClientBuilder.build(), settings, new DefaultSystemPromptBuilder(), wireMapper);

    server.expect(requestTo(BASE_URL + "/chat/completions"))
        .andExpect(jsonPath("$.reasoning_effort").value("none"))
        .andRespond(withSuccess(chatResponseWithContent(minimalResultJson()), MediaType.APPLICATION_JSON));

    noneClient.generate(sampleRequest());
    server.verify();
  }

  @Test
  void rejectsMissingOrCoercedChannelAssessmentScalars() throws Exception {
    List<String> invalidBodies = List.of(
        minimalResultJson().replace("\"score\": 50,", "\"score\": \"50\","),
        minimalResultJson().replace("\"score\": 50,", "\"score\": 50.7,"),
        minimalResultJson().replace("\"score\": 50,", ""),
        minimalResultJson().replace("\"plus\": true", "\"plus\": \"true\""),
        minimalResultJson().replace("\"plus\": true", "\"plus\": null"),
        minimalResultJson().replace("\"plus\": true,", ""),
        minimalResultJson().replace("\"checklist\": [true]", "\"checklist\": [\"true\"]"),
        minimalResultJson().replace("\"checklist\": [true]", "\"checklist\": [1]"),
        minimalResultJson().replace("\"how_to_improve\": [\"совет\"]", "\"how_to_improve\": [1]"));
    for (int i = 0; i < invalidBodies.size(); i++) {
      server.expect(requestTo(BASE_URL + "/chat/completions"))
          .andRespond(withSuccess(chatResponseWithContent(invalidBodies.get(i)), MediaType.APPLICATION_JSON));
    }
    for (String invalidBody : invalidBodies) {
      assertThatThrownBy(() -> client.generate(sampleRequest()))
          .as("invalid model assessment: %s", invalidBody)
          .isInstanceOf(AiClientException.class);
    }
    server.verify();
  }

  private String minimalResultJson() {
    return """
        {
          "channels": [
            {
              "channel_id": "avito",
              "titles": ["Заголовок"],
              "text": "Текст",
              "score": 50,
              "why": [
                {"plus": true, "text": "причина 1"},
                {"plus": true, "text": "причина 2"},
                {"plus": false, "text": "причина 3"}
              ],
              "how_to_improve": ["совет"],
              "checklist": [true],
              "photos": {"top": [], "rest": [], "excluded": []}
            }
          ]
        }
        """;
  }
}
