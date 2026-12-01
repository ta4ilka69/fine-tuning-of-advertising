package com.adtune.backend.ai;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonCreator;
import java.util.List;

/**
 * Ответ генерации. Модель возвращает материалы и самостоятельную оценку
 * внутри каждого результата площадки. Старые корневые поля оценки сохранены
 * только для совместимости с Java-конструкторами; при чтении модельного JSON
 * они не выводятся из оценок площадок.
 *
 * @param score        устаревшее корневое поле; не используется для оценки площадок
 * @param why          устаревшие корневые причины; не используются для оценки площадок
 * @param howToImprove устаревшие корневые советы; не используются для оценки площадок
 * @param channels     результаты по каждой выбранной площадке
 */
public record AdGenerationResult(
    int score,
    List<Reason> why,
    @JsonProperty("how_to_improve") List<String> howToImprove,
    List<ChannelOutcome> channels) {

  public AdGenerationResult {
    why = why == null ? List.of() : List.copyOf(why);
    howToImprove = howToImprove == null ? List.of() : List.copyOf(howToImprove);
    channels = channels == null ? List.of() : List.copyOf(channels);
  }

  /** Model responses contain only per-channel results; never synthesize legacy globals. */
  @JsonCreator
  public static AdGenerationResult fromChannels(
      @JsonProperty("channels") List<ChannelOutcome> channels) {
    return new AdGenerationResult(0, List.of(), List.of(), channels);
  }

  /** Одна причина оценки площадки: сильная (plus=true) или слабая сторона. */
  public record Reason(Boolean plus, String text) {
  }

  /**
   * Материалы для одной площадки.
   *
   * @param channelId площадка, к которой относится результат
   * @param titles    варианты заголовка
   * @param text      текст объявления
   * @param score     независимая оценка площадки от 0 до 100
   * @param why       причины именно этой оценки; не менее трёх
   * @param howToImprove практичные советы для этой площадки
   * @param checklist отметки чек-листа по правилам площадки, в том же порядке
   * @param photos    рекомендованный порядок фотографий
   */
  public record ChannelOutcome(
      @JsonProperty("channel_id") String channelId,
      List<String> titles,
      String text,
      Integer score,
      List<Reason> why,
      @JsonProperty("how_to_improve") List<String> howToImprove,
      List<Boolean> checklist,
      PhotoPlan photos) {

    public ChannelOutcome {
      titles = titles == null ? List.of() : List.copyOf(titles);
      why = why == null ? List.of() : List.copyOf(why);
      howToImprove = howToImprove == null ? List.of() : List.copyOf(howToImprove);
      checklist = checklist == null ? List.of() : List.copyOf(checklist);
    }

    /** Compatibility constructor for non-parser fixtures; strict model mapping rejects empty assessment. */
    public ChannelOutcome(String channelId, List<String> titles, String text,
        List<Boolean> checklist, PhotoPlan photos) {
      this(channelId, titles, text, null, List.of(), List.of(), checklist, photos);
    }
  }

  /**
   * Порядок фотографий: первые позиции, остальные и исключённые.
   * Идентификаторы — только из числа переданных в запросе.
   */
  public record PhotoPlan(
      List<TopPhoto> top,
      List<String> rest,
      List<String> excluded) {

    public PhotoPlan {
      top = top == null ? List.of() : List.copyOf(top);
      rest = rest == null ? List.of() : List.copyOf(rest);
      excluded = excluded == null ? List.of() : List.copyOf(excluded);
    }
  }

  /** Фотография на первой позиции с объяснением выбора. */
  public record TopPhoto(
      @JsonProperty("photo_id") String photoId,
      String why) {
  }
}
