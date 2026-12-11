package com.allanlewis.homelabwatchman.api.dto;

import java.time.Instant;
import java.util.List;

public record ScanRunDetailDto(
        Long id,
        Instant startedAt,
        Instant finishedAt,
        int candidatesFound,
        int prsOpened,
        List<ScanRunOutcomeDto> outcomes) {
}
