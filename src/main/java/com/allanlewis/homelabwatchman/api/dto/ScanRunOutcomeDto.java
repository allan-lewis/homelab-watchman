package com.allanlewis.homelabwatchman.api.dto;

public record ScanRunOutcomeDto(String identifier, String file, String updateKind, String prStatus, String prUrl) {
}
