package com.adtune.backend.ai.routerai;

import com.adtune.backend.ai.AiClientException;
import com.adtune.backend.ai.PhotoCorrectionClient;
import com.adtune.backend.config.PhotoCorrectionProperties;
import com.adtune.backend.photo.correction.PhotoCorrectionImageValidator;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.Base64;
import java.util.Set;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/** RouterAI POST /images with one inline reference and a bounded base64 response. */
public class RouterAiPhotoCorrectionClient implements PhotoCorrectionClient {
  static final int MAX_JSON_BYTES = 20_100_000;
  private final RestClient client;
  private final PhotoCorrectionProperties properties;
  private final ObjectMapper mapper;

  public RouterAiPhotoCorrectionClient(RestClient client, PhotoCorrectionProperties properties) {
    this.client = client;
    this.properties = properties;
    this.mapper = new ObjectMapper();
    mapper.enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    mapper.getFactory().setStreamReadConstraints(StreamReadConstraints.builder()
        .maxStringLength(20_000_000).maxNestingDepth(30).build());
  }

  @Override
  public boolean isConfigured() {
    return properties.apiKey() != null && !properties.apiKey().isBlank()
        && properties.model() != null && !properties.model().isBlank();
  }

  @Override
  public CorrectedImage edit(byte[] image, String mimeType, String instruction) {
    if (!isConfigured()) throw new AiClientException(AiClientException.NOT_CONFIGURED,
        "Не заданы ключ и модель редактора фотографий.");
    if (mimeType == null || !Set.of("image/jpeg", "image/png").contains(mimeType)
        || image == null || image.length == 0 || image.length > PhotoCorrectionImageValidator.MAX_BYTES
        || instruction == null || instruction.isBlank()) {
      throw new IllegalArgumentException("Нужны исходное фото и серверная инструкция исправления.");
    }
    var request = mapper.createObjectNode();
    request.put("model", properties.model());
    request.put("prompt", "Выполни только указанную правку исходной фотографии. "
        + "Сохрани ракурс, геометрию помещения, отделку и остальные предметы.\n" + instruction);
    request.put("n", 1);
    request.put("output_format", "png");
    request.putArray("input_references").addObject().put("type", "image_url")
        .putObject("image_url").put("url", "data:" + mimeType + ";base64,"
            + Base64.getEncoder().encodeToString(image));
    try {
      return client.post().uri("/images").body(request).exchange((httpRequest, response) -> {
        if (!response.getStatusCode().is2xxSuccessful()) {
          // Provider errors may echo credentials, prompts and source images. Never expose their body.
          throw new AiClientException(AiClientException.REQUEST_FAILED,
              "Редактор фотографий вернул HTTP " + response.getStatusCode().value() + ".");
        }
        byte[] json = response.getBody().readNBytes(MAX_JSON_BYTES + 1);
        if (json.length > MAX_JSON_BYTES) throw badResponse();
        return decode(json);
      });
    } catch (RestClientException e) {
      throw new AiClientException(AiClientException.REQUEST_FAILED,
          "Не удалось получить ответ редактора фотографий.");
    }
  }

  private CorrectedImage decode(byte[] json) {
    try {
      var tree = mapper.readTree(json);
      if (tree == null) throw badResponse();
      var data = tree.path("data");
      if (!data.isArray() || data.size() != 1) throw badResponse();
      var encoded = data.get(0).path("b64_json");
      if (!encoded.isTextual() || encoded.textValue().isEmpty()
          || encoded.textValue().length() > 20_000_000) throw badResponse();
      byte[] decoded = Base64.getDecoder().decode(encoded.textValue());
      if (decoded.length == 0 || decoded.length > PhotoCorrectionImageValidator.MAX_BYTES) throw badResponse();
      // MIME and image validity are checked by the worker, independently of this provider adapter.
      return new CorrectedImage(decoded);
    } catch (IOException | IllegalArgumentException e) {
      throw badResponse();
    }
  }

  private static AiClientException badResponse() {
    return new AiClientException(AiClientException.BAD_RESPONSE,
        "Редактор не вернул одно изображение допустимого размера в base64.");
  }
}
