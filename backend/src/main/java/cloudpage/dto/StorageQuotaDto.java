package cloudpage.dto;

import io.swagger.v3.oas.annotations.media.Schema;

public record StorageQuotaDto(
    @Schema(
            description = "Active storage usage in bytes, excluding Trash",
            minimum = "0",
            requiredMode = Schema.RequiredMode.REQUIRED)
        long usedBytes,
    @Schema(
            description = "Storage limit in bytes, or null when unlimited",
            types = {"integer", "null"},
            format = "int64",
            requiredMode = Schema.RequiredMode.REQUIRED)
        Long quotaBytes) {}
