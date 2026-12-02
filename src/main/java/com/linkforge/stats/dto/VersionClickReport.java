package com.linkforge.stats.dto;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;

public record VersionClickReport(LocalDateTime from, LocalDateTime asOf, String timezone,
                                 long totalClicks, List<Bucket> buckets) {
    @Data
    public static class Bucket {
        /** Null when the click predates version attribution. */
        private Long version;
        /** Null for a single-target redirect. */
        private String variant;
        private long clicks;
    }
}
