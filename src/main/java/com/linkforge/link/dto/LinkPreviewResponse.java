package com.linkforge.link.dto;

import java.util.List;

public record LinkPreviewResponse(Long version, String originalUrl, Fallback fallback,
                                  List<Candidate> candidates) {
    public enum Fallback { SINGLE_TARGET, NO_MATCH_USE_ALL }

    public record Candidate(String key, String url, int weight, double probability) {}
}
