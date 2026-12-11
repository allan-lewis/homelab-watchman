package com.allanlewis.homelabwatchman.api.dto;

import java.time.Instant;

public record ScanRunSummaryDto(Long id, Instant startedAt, Instant finishedAt, int candidatesFound, int prsOpened) {
}
