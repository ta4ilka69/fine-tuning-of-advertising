package com.adtune.backend.ai.openai;

import com.adtune.backend.ai.AdGenerationClient;
import com.adtune.backend.ai.AdGenerationRequest;
import com.adtune.backend.ai.AdGenerationResult;
import com.adtune.backend.ai.AiClientException;
import com.adtune.backend.ai.ChannelAiInput;
import com.adtune.backend.ai.SystemPromptBuilder;
import com.adtune.backend.config.AiProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.ClientHttpRequestFactorySettings;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * Имплементация через OpenAI Chat Completions API с гарантированным JSON-ответом
 * (response_format = json_schema, strict). Работает с любым API-совместимым
 * шлюзом — базовый URL настраивается.
 */
public class OpenAiAdGenerationClient implements AdGenerationClient {

  private static final Logger log = LoggerFactory.getLogger(OpenAiAdGenerationClient.class);
  private static final String SCHEMA_NAME = "ad_generation_result";

  /**
   * Схема ответа модели. Ключи совпадают с JSON-представлением
   * {@link AdGenerationResult} и моделью данных проекта.
   */
  private static final String RESULT_SCHEMA = """
      {
        "type": "object",
        "additionalProperties": false,
        "required": ["channels"],
        "properties": {
          "channels": {
            "type": "array",
            "minItems": 1,
            "items": {
              "type": "object",
              "additionalProperties": false,
              "required": ["channel_id", "titles", "text", "score", "why", "how_to_improve", "checklist", "photos"],
              "properties": {
                "channel_id": { "type": "string" },
                "titles": { "type": "array", "minItems": 1, "maxItems": 3, "items": { "type": "string" } },
                "text": { "type": "string" },
                "score": { "type": "integer", "minimum": 0, "maximum": 100 },
                "why": {
                  "type": "array", "minItems": 3,
                  "items": {
                    "type": "object", "additionalProperties": false,
                    "required": ["plus", "text"],
                    "properties": { "plus": { "type": "boolean" }, "text": { "type": "string" } }
                  }
                },
                "how_to_improve": { "type": "array", "minItems": 1, "items": { "type": "string" } },
                "checklist": { "type": "array", "items": { "type": "boolean" } },
                "photos": {
                  "type": "object",
                  "additionalProperties": false,
                  "required": ["top", "rest", "excluded"],
                  "properties": {
                    "top": {
                      "type": "array",
                      "maxItems": 3,
                      "items": {
                        "type": "object",
                        "additionalProperties": false,
                        "required": ["photo_id", "why"],
                        "properties": {
                          "photo_id": { "type": "string" },
                          "why": { "type": "string" }
                        }
                      }
                    },
                    "rest": { "type": "array", "items": { "type": "string" } },
                    "excluded": { "type": "array", "items": { "type": "string" } }
                  }
                }
              }
            }
          }
        }
      }
      """;

  private final RestClient restClient;
  private final String apiKey;
  private final AiProperties.OpenAi.Model model;
  private final SystemPromptBuilder promptBuilder;
  private final ObjectMapper jsonMapper;
  private final JsonNode resultSchema;

  /**
   * Маппер wire-формата OpenAI: snake_case, лишние поля ответа игнорируются,
   * null-поля запроса (например, не заданный reasoning_effort) не отправляются.
   */
  public static ObjectMapper wireMapper() {
    return JsonMapper.builder()
        .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .serializationInclusion(JsonInclude.Include.NON_NULL)
        .build();
  }

  public OpenAiAdGenerationClient(RestClient restClient,
      AiProperties.OpenAi settings,
      SystemPromptBuilder promptBuilder,
      ObjectMapper jsonMapper) {
    this.restClient = restClient;
    this.apiKey = settings.apiKey();
    this.model = normalizeModel(settings.generation());
    this.promptBuilder = promptBuilder;
    this.jsonMapper = jsonMapper;
    try {
      this.resultSchema = jsonMapper.readTree(RESULT_SCHEMA);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("Некорректная встроенная схема ответа модели", e);
    }
  }

  /**
   * Превращает пустой reasoning_effort в null (не отправлять), остальное
   * обрезает по краям и приводит к нижнему регистру. Набор значений зависит
   * от модели и меняется вместе с линейками, поэтому бэкенд его не ограничивает:
   * неверное значение отвергнет сам провайдер с точным списком допустимых.
   */
  static AiProperties.OpenAi.Model normalizeModel(AiProperties.OpenAi.Model model) {
    String effort = model.reasoningEffort();
    if (effort == null || effort.isBlank()) {
      return new AiProperties.OpenAi.Model(model.model(), null);
    }
    return new AiProperties.OpenAi.Model(model.model(), effort.trim().toLowerCase());
  }

  /** Настраивает билдер RestClient под wire-формат OpenAI (snake_case, таймаут, ключ). */
  public static RestClient.Builder configureRestClient(RestClient.Builder builder,
      String baseUrl,
      String apiKey,
      Duration readTimeout,
      ObjectMapper jsonMapper) {
    return builder
        .baseUrl(baseUrl)
        .requestFactory(ClientHttpRequestFactoryBuilder.jdk()
            .build(ClientHttpRequestFactorySettings.defaults().withReadTimeout(readTimeout)))
        .messageConverters(converters -> {
          converters.removeIf(MappingJackson2HttpMessageConverter.class::isInstance);
          converters.add(new MappingJackson2HttpMessageConverter(jsonMapper));
        })
        .defaultHeader(HttpHeaders.AUTHORIZATION,
            "Bearer " + (apiKey == null ? "" : apiKey))
        .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE);
  }

  @Override
  public AdGenerationResult generate(AdGenerationRequest request) {
    if (apiKey == null || apiKey.isBlank()) {
      throw new AiClientException(AiClientException.NOT_CONFIGURED,
          "Не задан ключ доступа к модели (OPENAI_API_KEY). Проверьте backend/.env.");
    }
    if (request.channels().isEmpty()) {
      throw new IllegalArgumentException("Запрос не содержит ни одной площадки для генерации.");
    }

    log.info("Запуск генерации: модель={}, площадки={}, фото={} шт., полей в params={}",
        model.model(),
        request.channels().stream().map(ChannelAiInput::channelId).toList(),
        request.photos().size(),
        request.params() == null ? 0 : request.params().size());

    ChatRequest chatRequest = new ChatRequest(
        model.model(),
        List.of(
            new ChatMessage("system", promptBuilder.buildSystemPrompt()),
            new ChatMessage("user", promptBuilder.buildUserPrompt(request))),
        new ResponseFormat("json_schema",
            new JsonSchemaFormat(SCHEMA_NAME, Boolean.TRUE, resultSchema)),
        model.reasoningEffort());

    long startedAt = System.nanoTime();
    ChatResponse response = callModel(chatRequest);
    String content = extractContent(response);
    AdGenerationResult result = parseResult(content);
    log.info("Модель {} (reasoning={}) вернула результат за {} мс: площадок={}, {}",
        model.model(),
        model.reasoningEffort() == null ? "default" : model.reasoningEffort(),
        (System.nanoTime() - startedAt) / 1_000_000,
        result.channels().size(),
        usageSummary(response.usage()));
    return result;
  }

  private static String usageSummary(Usage usage) {
    if (usage == null || usage.totalTokens() == null) {
      return "токенов=?";
    }
    Integer reasoning = usage.completionTokensDetails() == null
        ? null
        : usage.completionTokensDetails().reasoningTokens();
    return reasoning == null
        ? "токенов=" + usage.totalTokens()
        : "токенов=" + usage.totalTokens() + " (reasoning=" + reasoning + ")";
  }

  /**
   * Ответ читается байтами и парсится вручную: при проблемах формата в лог
   * попадает само тело ответа, а не безликая ошибка конвертера, а UTF-8
   * определяется корректно (String-конвертер декодировал бы как ISO-8859-1).
   */
  private ChatResponse callModel(ChatRequest chatRequest) {
    byte[] rawBody;
    try {
      rawBody = restClient.post()
          .uri("/chat/completions")
          .body(chatRequest)
          .retrieve()
          .body(byte[].class);
    } catch (RestClientResponseException e) {
      String body = e.getResponseBodyAsString();
      log.error("Модель вернула HTTP {}: {}", e.getStatusCode().value(), truncate(body, 2000), e);
      throw new AiClientException(AiClientException.REQUEST_FAILED,
          "Модель вернула ошибку HTTP " + e.getStatusCode().value() + ": " + truncate(body, 500), e);
    } catch (RestClientException e) {
      Throwable root = NestedExceptionUtils.getMostSpecificCause(e);
      log.error("Не удалось обратиться к модели: {}", root.getMessage(), e);
      throw new AiClientException(AiClientException.REQUEST_FAILED,
          "Не удалось обратиться к модели: " + root.getMessage(), e);
    }
    if (rawBody == null || rawBody.length == 0) {
      log.error("Модель вернула пустое тело ответа (HTTP 200)");
      throw new AiClientException(AiClientException.BAD_RESPONSE,
          "Модель вернула пустой ответ.");
    }
    try {
      return jsonMapper.readValue(rawBody, ChatResponse.class);
    } catch (IOException e) {
      log.error("Ответ модели не соответствует формату Chat Completions: {}. Тело ответа: {}",
          e.getMessage(), truncate(new String(rawBody, StandardCharsets.UTF_8), 2000), e);
      throw new AiClientException(AiClientException.BAD_RESPONSE,
          "Модель вернула ответ в неожиданном формате: " + e.getMessage(), e);
    }
  }

  private String extractContent(ChatResponse response) {
    if (response.choices() == null || response.choices().isEmpty()
        || response.choices().get(0).message() == null
        || response.choices().get(0).message().content() == null
        || response.choices().get(0).message().content().isBlank()) {
      throw new AiClientException(AiClientException.BAD_RESPONSE,
          "В ответе модели нет содержимого.");
    }
    return response.choices().get(0).message().content();
  }

  private AdGenerationResult parseResult(String content) {
    try {
      JsonNode raw = jsonMapper.readTree(content);
      validateAssessmentTypes(raw);
      return jsonMapper.readValue(content, AdGenerationResult.class);
    } catch (JsonProcessingException e) {
      log.error("Содержимое модели не разобрать как JSON результата: {}. Содержимое: {}",
          e.getOriginalMessage(), truncate(content, 2000), e);
      throw new AiClientException(AiClientException.BAD_RESPONSE,
          "Модель вернула ответ, который не удалось разобрать как JSON результата: "
              + e.getOriginalMessage(), e);
    }
  }

  /** Reject Jackson's permissive scalar coercions for assessment fields. */
  private static void validateAssessmentTypes(JsonNode root) throws JsonProcessingException {
    JsonNode channels = root == null ? null : root.get("channels");
    if (channels == null || !channels.isArray() || channels.isEmpty()) {
      throw new JsonProcessingException("channels must be a non-empty array") {};
    }
    for (JsonNode channel : channels) {
      JsonNode score = channel.path("score");
      if (!score.isIntegralNumber() || !score.canConvertToInt()
          || score.intValue() < 0 || score.intValue() > 100) {
        throw new JsonProcessingException("channel score must be an integer from 0 to 100") {};
      }
      JsonNode why = channel.path("why");
      if (!why.isArray() || why.size() < 3) {
        throw new JsonProcessingException("channel why must contain at least three reasons") {};
      }
      for (JsonNode reason : why) {
        JsonNode reasonText = reason.path("text");
        if (!reason.path("plus").isBoolean() || !reasonText.isTextual()
            || reasonText.textValue().isBlank()) {
          throw new JsonProcessingException("reason plus and text must have valid JSON types") {};
        }
      }
      JsonNode advice = channel.path("how_to_improve");
      if (!advice.isArray() || advice.isEmpty()) {
        throw new JsonProcessingException("how_to_improve must be a non-empty array") {};
      }
      for (JsonNode item : advice) {
        if (!item.isTextual() || item.textValue().isBlank()) {
          throw new JsonProcessingException("how_to_improve items must be non-blank strings") {};
        }
      }
      JsonNode checklist = channel.path("checklist");
      if (!checklist.isArray()) {
        throw new JsonProcessingException("checklist must be an array") {};
      }
      for (JsonNode passed : checklist) {
        if (!passed.isBoolean()) {
          throw new JsonProcessingException("checklist values must be booleans") {};
        }
      }
    }
  }

  private static String truncate(String text, int limit) {
    if (text == null) {
      return "";
    }
    return text.length() <= limit ? text : text.substring(0, limit) + "…";
  }

  // ----- wire-формат OpenAI; сериализуется ObjectMapper'ом в snake_case -----

  record ChatRequest(String model, List<ChatMessage> messages, ResponseFormat responseFormat,
      String reasoningEffort) {
  }

  record ChatMessage(String role, String content) {
  }

  record ResponseFormat(String type, JsonSchemaFormat jsonSchema) {
  }

  record JsonSchemaFormat(String name, Boolean strict, JsonNode schema) {
  }

  record ChatResponse(List<Choice> choices, Usage usage) {
  }

  record Choice(int index, ChatMessage message, String finishReason) {
  }

  record Usage(Integer totalTokens, CompletionTokensDetails completionTokensDetails) {
  }

  record CompletionTokensDetails(Integer reasoningTokens) {
  }
}
