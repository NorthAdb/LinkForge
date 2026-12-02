package com.linkforge.link.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.time.OffsetDateTime;
import java.util.List;

public record LinkPreviewRequest(
        @Positive Long version,
        @Valid Draft draft,
        @NotBlank @Size(max = 16) String device,
        @NotBlank @Size(max = 16) String os,
        @Size(max = 64) String language,
        @NotNull OffsetDateTime at) {

    public record Draft(
            @NotBlank @Size(max = 2048) String originalUrl,
            @NotNull @Size(max = 10) List<@NotNull @Valid VariantSpec> variants) {}
}
