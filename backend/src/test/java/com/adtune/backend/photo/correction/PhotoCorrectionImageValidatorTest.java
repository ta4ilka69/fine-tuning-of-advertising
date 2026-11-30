package com.adtune.backend.photo.correction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

class PhotoCorrectionImageValidatorTest {
  @Test
  void acceptsDecodedPngAndJpegAndDeterminesActualMime() throws Exception {
    assertThat(PhotoCorrectionImageValidator.validate(image("png"))).isEqualTo("image/png");
    assertThat(PhotoCorrectionImageValidator.validate(image("jpeg"))).isEqualTo("image/jpeg");
  }

  @Test
  void rejectsEmptyOversizedUnsupportedAndTruncatedFiles() throws Exception {
    byte[] png = image("png");
    byte[] jpeg = image("jpeg");
    for (byte[] bad : new byte[][] {null, new byte[0], new byte[15_000_001], {1, 2, 3},
        image("gif"), Arrays.copyOf(png, png.length - 12), Arrays.copyOf(jpeg, jpeg.length - 2)}) {
      assertThatThrownBy(() -> PhotoCorrectionImageValidator.validate(bad)).isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void rejectsHugeDimensionsBeforePixelAllocation() throws Exception {
    byte[] png = image("png");
    ByteBuffer.wrap(png, 16, 8).putInt(100_000).putInt(100_000);
    CRC32 crc = new CRC32();
    crc.update(png, 12, 17);
    ByteBuffer.wrap(png, 29, 4).putInt((int) crc.getValue());
    assertThatThrownBy(() -> PhotoCorrectionImageValidator.validate(png))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("40");
  }

  private static byte[] image(String format) throws Exception {
    var out = new ByteArrayOutputStream();
    ImageIO.write(new BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB), format, out);
    return out.toByteArray();
  }
}
