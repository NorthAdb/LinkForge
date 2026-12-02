package com.linkforge.link.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

public record RollbackLinkRequest(
        @NotNull(message = "expectedVersion is required")
        @Positive(message = "expectedVersion must be positive")
        Long expectedVersion) {}
