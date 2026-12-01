package com.adtune.backend;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.SpringBootTest;

/** Проверяет запуск с реальной БД и миграциями, без реального ключа модели. */
@SpringBootTest(properties = {
    "spring.datasource.url=${DB_TEST_URL}",
    "adtune.ai.openai.api-key=test-key"})
@EnabledIfEnvironmentVariable(named = "DB_TEST_URL", matches = ".+")
class AdTuneBackendApplicationTests {

  @Test
  void contextLoads() {
  }
}
