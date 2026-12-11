package com.allanlewis.homelabwatchman.api;

import com.allanlewis.homelabwatchman.api.dto.ScanRunDetailDto;
import com.allanlewis.homelabwatchman.api.dto.ScanRunOutcomeDto;
import com.allanlewis.homelabwatchman.api.dto.ScanRunSummaryDto;
import com.allanlewis.homelabwatchman.persist.ScanRun;
import com.allanlewis.homelabwatchman.persist.ScanRunOutcome;
import com.allanlewis.homelabwatchman.persist.ScanRunOutcomeRepository;
import com.allanlewis.homelabwatchman.persist.ScanRunRepository;
import org.springframework.context.annotation.Profile;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/runs")
@Profile("server")
public class ScanRunController {

    private final ScanRunRepository scanRunRepository;
    private final ScanRunOutcomeRepository scanRunOutcomeRepository;

    public ScanRunController(ScanRunRepository scanRunRepository, ScanRunOutcomeRepository scanRunOutcomeRepository) {
        this.scanRunRepository = scanRunRepository;
        this.scanRunOutcomeRepository = scanRunOutcomeRepository;
    }

    @GetMapping
    public Page<ScanRunSummaryDto> listRuns(Pageable pageable) {
        Pageable sorted = PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(),
                Sort.by("startedAt").descending());
        return scanRunRepository.findAll(sorted).map(ScanRunController::toSummaryDto);
    }

    @GetMapping("/{id}")
    public ScanRunDetailDto getRun(@PathVariable Long id) {
        ScanRun run = scanRunRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));

        var outcomes = scanRunOutcomeRepository.findByScanRunId(id).stream()
                .map(ScanRunController::toOutcomeDto)
                .toList();

        return new ScanRunDetailDto(
                run.getId(), run.getStartedAt(), run.getFinishedAt(),
                run.getCandidatesFound(), run.getPrsOpened(), outcomes);
    }

    private static ScanRunSummaryDto toSummaryDto(ScanRun run) {
        return new ScanRunSummaryDto(
                run.getId(), run.getStartedAt(), run.getFinishedAt(), run.getCandidatesFound(), run.getPrsOpened());
    }

    private static ScanRunOutcomeDto toOutcomeDto(ScanRunOutcome outcome) {
        return new ScanRunOutcomeDto(
                outcome.getIdentifier(),
                outcome.getFile(),
                outcome.getUpdateKind() != null ? outcome.getUpdateKind().name() : null,
                outcome.getPrStatus(),
                outcome.getPrUrl());
    }
}
