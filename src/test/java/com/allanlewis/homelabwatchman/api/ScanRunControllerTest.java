package com.allanlewis.homelabwatchman.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import com.allanlewis.homelabwatchman.persist.ScanRun;
import com.allanlewis.homelabwatchman.persist.ScanRunOutcome;
import com.allanlewis.homelabwatchman.persist.ScanRunOutcomeRepository;
import com.allanlewis.homelabwatchman.persist.ScanRunRepository;
import com.allanlewis.homelabwatchman.plan.UpdateKind;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

@WebMvcTest(ScanRunController.class)
@ActiveProfiles("server")
class ScanRunControllerTest {

    @Autowired
    private MockMvcTester mvc;

    @MockitoBean
    private ScanRunRepository scanRunRepository;

    @MockitoBean
    private ScanRunOutcomeRepository scanRunOutcomeRepository;

    @Test
    void listRunsReturnsSummaries() {
        ScanRun run = scanRun(5, 2);
        when(scanRunRepository.findAll(any(Pageable.class))).thenReturn(new PageImpl<>(List.of(run)));

        mvc.get().uri("/api/runs")
                .assertThat().hasStatusOk()
                .bodyJson().extractingPath("$.content[0].candidatesFound").isEqualTo(5);
    }

    @Test
    void getRunReturnsDetailWithOutcomes() {
        ScanRun run = scanRun(3, 1);
        when(scanRunRepository.findById(42L)).thenReturn(Optional.of(run));

        ScanRunOutcome outcome = new ScanRunOutcome();
        outcome.setIdentifier("a/a");
        outcome.setFile("a.nix");
        outcome.setUpdateKind(UpdateKind.VERSION_BUMP);
        outcome.setPrStatus("CREATED");
        outcome.setPrUrl("https://example/pr/1");
        when(scanRunOutcomeRepository.findByScanRunId(42L)).thenReturn(List.of(outcome));

        mvc.get().uri("/api/runs/42")
                .assertThat().hasStatusOk()
                .bodyJson().extractingPath("$.outcomes[0].identifier").isEqualTo("a/a");
    }

    @Test
    void getRunReturns404WhenMissing() {
        when(scanRunRepository.findById(99L)).thenReturn(Optional.empty());

        mvc.get().uri("/api/runs/99").assertThat().hasStatus4xxClientError();
    }

    private static ScanRun scanRun(int candidatesFound, int prsOpened) {
        ScanRun run = new ScanRun();
        run.setStartedAt(Instant.now());
        run.setFinishedAt(Instant.now());
        run.setCandidatesFound(candidatesFound);
        run.setPrsOpened(prsOpened);
        return run;
    }
}
