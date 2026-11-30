package com.adtune.backend.photo.correction;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;

/** Checks the actual image, including dimensions before allocating decoded pixels. */
public final class PhotoCorrectionImageValidator {
  public static final int MAX_BYTES = 15_000_000;
  private static final long MAX_PIXELS = 40_000_000;

  private PhotoCorrectionImageValidator() { }

  public static String validate(byte[] content) {
    if (content == null || content.length == 0 || content.length > MAX_BYTES) {
      throw new IllegalArgumentException("Изображение должно занимать от 1 до 15 000 000 байт.");
    }
    try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(content))) {
      var readers = ImageIO.getImageReaders(input);
      if (!readers.hasNext()) throw invalid();
      ImageReader reader = readers.next();
      try {
        String format = reader.getFormatName();
        String mime = switch (format.toLowerCase(java.util.Locale.ROOT)) {
          case "png" -> "image/png";
          case "jpeg", "jpg" -> "image/jpeg";
          default -> throw invalid();
        };
        if (mime.equals("image/jpeg")) {
          if (content.length < 4 || content[content.length - 2] != (byte) 0xff
              || content[content.length - 1] != (byte) 0xd9) throw invalid();
        } else {
          // Require the complete IEND chunk, rather than accepting a truncated PNG stream.
          byte[] end = { 0, 0, 0, 0, 73, 69, 78, 68, (byte) 174, 66, 96, (byte) 130 };
          if (content.length < end.length || !java.util.Arrays.equals(end,
              java.util.Arrays.copyOfRange(content, content.length - end.length, content.length))) throw invalid();
        }
        // ImageIO can decode a truncated JPEG with warnings. Such a preview is rejected.
        boolean[] warned = { false };
        reader.addIIOReadWarningListener((source, warning) -> warned[0] = true);
        reader.setInput(input, true, true);
        int width = reader.getWidth(0);
        int height = reader.getHeight(0);
        if (width <= 0 || height <= 0 || (long) width * height > MAX_PIXELS) throw invalid();
        var decoded = reader.read(0);
        if (decoded == null || warned[0]) throw invalid();
        decoded.flush();
        return mime;
      } finally {
        reader.dispose();
      }
    } catch (IOException e) {
      throw new IllegalArgumentException("Ответ редактора не содержит корректного JPEG или PNG.", e);
    }
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("Нужен корректный JPEG или PNG не более 40 мегапикселей.");
  }
}
