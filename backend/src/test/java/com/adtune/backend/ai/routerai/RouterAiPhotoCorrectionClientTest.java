package com.adtune.backend.ai.routerai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

import com.adtune.backend.ai.AiClientException;
import com.adtune.backend.config.PhotoCorrectionProperties;
import java.time.Duration;
import java.util.Base64;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class RouterAiPhotoCorrectionClientTest {
  private RestClient.Builder builder;
  private MockRestServiceServer server;
  private RouterAiPhotoCorrectionClient client;

  @BeforeEach
  void setup() {
    builder = RestClient.builder().baseUrl("https://image.test/api/v1")
        .defaultHeader("Authorization", "Bearer private-test-key");
    server = MockRestServiceServer.bindTo(builder).build();
    client = new RouterAiPhotoCorrectionClient(builder.build(), settings("private-test-key", "image-model"));
  }

  @Test
  void sendsOneReferenceAndServerInstructionAndDecodesImage() {
    byte[] source = { 1, 2, 3 };
    byte[] result = { 4, 5, 6 };
    server.expect(requestTo("https://image.test/api/v1/images"))
        .andExpect(method(HttpMethod.POST)).andExpect(header("Authorization", "Bearer private-test-key"))
        .andExpect(jsonPath("$.model").value("image-model"))
        .andExpect(jsonPath("$.n").value(1))
        .andExpect(jsonPath("$.output_format").value("png"))
        .andExpect(jsonPath("$.input_references.length()").value(1))
        .andExpect(jsonPath("$.input_references[0].image_url.url").value("data:image/png;base64,AQID"))
        .andExpect(jsonPath("$.prompt").value(org.hamcrest.Matchers.containsString("Убрать коробку справа")))
        .andExpect(jsonPath("$.messages").doesNotExist())
        .andRespond(withSuccess("{\"data\":[{\"b64_json\":\"" + Base64.getEncoder().encodeToString(result)
            + "\"}],\"usage\":{\"cost\":1}}", MediaType.APPLICATION_JSON));
    assertThat(client.edit(source, "image/png", "Убрать коробку справа").content()).isEqualTo(result);
    server.verify();
  }

  @ParameterizedTest
  @ValueSource(strings = {"", " "})
  void missingKeyOrModelDoesNotSendRequest(String missing) {
    for (var config : new PhotoCorrectionProperties[] {settings(missing, "model"), settings("key", missing)}) {
      var unavailable = new RouterAiPhotoCorrectionClient(builder.build(), config);
      assertThat(unavailable.isConfigured()).isFalse();
      assertThatThrownBy(() -> unavailable.edit(new byte[]{1}, "image/png", "Убрать коробку"))
          .isInstanceOfSatisfying(AiClientException.class,
              e -> assertThat(e.code()).isEqualTo(AiClientException.NOT_CONFIGURED));
    }
    server.verify();
  }

  @Test
  void errorBodyCannotLeakSourcePromptOrCredentials() {
    server.expect(requestTo("https://image.test/api/v1/images"))
        .andRespond(withStatus(HttpStatus.UNAUTHORIZED).body("private-test-key data:image/png;base64,SECRET"));
    assertThatThrownBy(() -> client.edit(new byte[]{1}, "image/png", "Убрать коробку"))
        .isInstanceOfSatisfying(AiClientException.class, e -> {
          assertThat(e.code()).isEqualTo(AiClientException.REQUEST_FAILED);
          assertThat(e.getMessage()).contains("401").doesNotContain("private-test-key", "SECRET");
          assertThat(e.getCause()).isNull();
        });
    server.verify();
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "null", "{}", "{\"data\":[]}", "{\"data\":[{\"url\":\"http://127.0.0.1/private\"}]}",
      "{\"data\":[{\"b64_json\":\"not base64!\"}]}", "{\"data\":[{\"b64_json\":\"\"}]}",
      "{\"data\":[{\"b64_json\":\"AQ==\"},{\"b64_json\":\"Ag==\"}]}",
      "{\"data\":[{\"b64_json\":\"AQ==\"}]} garbage"})
  void rejectsInvalidResultsAndNeverFetchesProviderUrls(String json) {
    server.expect(requestTo("https://image.test/api/v1/images"))
        .andRespond(withSuccess(json, MediaType.APPLICATION_JSON));
    assertThatThrownBy(() -> client.edit(new byte[]{1}, "image/png", "Убрать коробку"))
        .isInstanceOfSatisfying(AiClientException.class,
            e -> assertThat(e.code()).isEqualTo(AiClientException.BAD_RESPONSE));
    server.verify();
  }

  @Test
  void boundsRawResponseBeforeJsonParsing() {
    byte[] oversized = new byte[RouterAiPhotoCorrectionClient.MAX_JSON_BYTES + 2];
    server.expect(requestTo("https://image.test/api/v1/images"))
        .andRespond(withSuccess(oversized, MediaType.APPLICATION_JSON));
    assertThatThrownBy(() -> client.edit(new byte[]{1}, "image/png", "Убрать коробку"))
        .isInstanceOfSatisfying(AiClientException.class,
            e -> assertThat(e.code()).isEqualTo(AiClientException.BAD_RESPONSE));
    server.verify();
  }

  @Test
  void configuredHttpClientTimesOutWhileReadingAnUnfinishedBody() throws Exception {
    var http = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    var handlers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
    http.setExecutor(handlers);
    http.createContext("/v1/images", exchange -> {
      exchange.getRequestBody().readAllBytes();
      exchange.sendResponseHeaders(200, 0);
      exchange.getResponseBody().write('{');
      exchange.getResponseBody().flush();
      try { new java.util.concurrent.CountDownLatch(1).await(1, java.util.concurrent.TimeUnit.SECONDS); }
      catch (InterruptedException e) { Thread.currentThread().interrupt(); }
      exchange.close();
    });
    http.start();
    try {
      var config = new PhotoCorrectionProperties("http://127.0.0.1:" + http.getAddress().getPort() + "/v1",
          "test-key", "test-model", Duration.ofMillis(150));
      var actual = new com.adtune.backend.config.PhotoCorrectionClientConfig().photoCorrectionClient(config);
      org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(3), () ->
          assertThatThrownBy(() -> actual.edit(new byte[]{1}, "image/png", "Убрать коробку"))
              .isInstanceOfSatisfying(AiClientException.class,
                  e -> assertThat(e.code()).isEqualTo(AiClientException.REQUEST_FAILED)));
    } finally {
      http.stop(0);
      handlers.shutdownNow();
    }
  }

  @Test
  void configuredHttpClientDoesNotFollowRedirectWithCredentials() throws Exception {
    var http = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    var forwarded = new java.util.concurrent.atomic.AtomicInteger();
    http.createContext("/v1/images", exchange -> {
      exchange.getRequestBody().readAllBytes();
      exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + http.getAddress().getPort() + "/private");
      exchange.sendResponseHeaders(302, -1);
      exchange.close();
    });
    http.createContext("/private", exchange -> {
      forwarded.incrementAndGet();
      exchange.sendResponseHeaders(200, -1);
      exchange.close();
    });
    http.start();
    try {
      var config = new PhotoCorrectionProperties("http://127.0.0.1:" + http.getAddress().getPort() + "/v1",
          "test-key", "test-model", Duration.ofSeconds(2));
      var actual = new com.adtune.backend.config.PhotoCorrectionClientConfig().photoCorrectionClient(config);
      assertThatThrownBy(() -> actual.edit(new byte[]{1}, "image/png", "Убрать коробку"))
          .isInstanceOfSatisfying(AiClientException.class, e -> assertThat(e.getMessage()).contains("302"));
      assertThat(forwarded).hasValue(0);
    } finally {
      http.stop(0);
    }
  }

  private static PhotoCorrectionProperties settings(String key, String model) {
    return new PhotoCorrectionProperties("https://image.test/api/v1", key, model, Duration.ofSeconds(3));
  }
}
