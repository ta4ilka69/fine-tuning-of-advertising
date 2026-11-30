package com.adtune.backend.ai;

/** Image-to-image editing; the instruction is a server snapshot, not client input. */
public interface PhotoCorrectionClient {
  CorrectedImage edit(byte[] image, String mimeType, String instruction);

  boolean isConfigured();

  record CorrectedImage(byte[] content) { }
}
