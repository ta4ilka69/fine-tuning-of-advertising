package com.adtune.backend.config;

import com.adtune.backend.ai.PhotoCorrectionClient;
import com.adtune.backend.ai.routerai.RouterAiPhotoCorrectionClient;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Configuration
@EnableConfigurationProperties(PhotoCorrectionProperties.class)
public class PhotoCorrectionClientConfig {
  @Bean
  public PhotoCorrectionClient photoCorrectionClient(PhotoCorrectionProperties settings) {
    Duration timeout = settings.requestTimeout();
    if (timeout == null || timeout.isZero() || timeout.isNegative()) {
      throw new IllegalArgumentException("photo.correction.request-timeout must be positive");
    }
    // Do not follow provider redirects with an Authorization header.
    var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    var factory = new JdkClientHttpRequestFactory(http);
    factory.setReadTimeout(timeout);
    var client = RestClient.builder().baseUrl(settings.baseUrl()).requestFactory(factory)
        .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + settings.apiKey())
        .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE).build();
    return new RouterAiPhotoCorrectionClient(client, settings);
  }
}
