package com.allanlewis.homelabwatchman.api.dto;

import java.time.Instant;

public record DependencyStateDto(
        String identifier,
        String file,
        String currentValue,
        String latestKnownValue,
        String updateKind,
        String lastPrUrl,
        String lastPrStatus,
        Instant lastCheckedAt) {
}
