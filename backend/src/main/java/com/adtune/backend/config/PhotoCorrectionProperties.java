package com.adtune.backend.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Separate credentials: a text provider key is never implicitly sent to the image provider. */
@ConfigurationProperties(prefix = "photo.correction")
public record PhotoCorrectionProperties(String baseUrl, String apiKey, String model, Duration requestTimeout) { }
