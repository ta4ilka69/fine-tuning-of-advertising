package com.adtune.backend.photo.correction;

import com.adtune.backend.db.PhotoImprovement;
import java.util.Map;

@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
public record PhotoCorrectionView(String id, String photoId, PhotoImprovement improvementType,
    String status, String previewUrl, Map<String, Object> error) { }
