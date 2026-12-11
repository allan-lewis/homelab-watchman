package com.allanlewis.homelabwatchman.persist;

import static org.assertj.core.api.Assertions.assertThat;

import com.allanlewis.homelabwatchman.plan.UpdateKind;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;

/**
 * New precedent for this project: no persistence-layer test existed before
 * this feature. @DataJpaTest gives a real (embedded) JPA/H2 context, which
 * matters here since the behavior under test - id generation, FK scoping,
 * nullable-field round-tripping - is exactly what a mock would paper over.
 */
@DataJpaTest
class ScanRunOutcomeRepositoryTest {

    @Autowired
    private ScanRunRepository scanRunRepository;

    @Autowired
    private ScanRunOutcomeRepository scanRunOutcomeRepository;

    @Test
    void findByScanRunIdReturnsOnlyRowsForThatRun() {
        ScanRun runA = persistScanRun();
        ScanRun runB = persistScanRun();

        ScanRunOutcome outcomeA = new ScanRunOutcome();
        outcomeA.setScanRun(runA);
        outcomeA.setIdentifier("a/a");
        outcomeA.setFile("a.nix");
        outcomeA.setUpdateKind(UpdateKind.VERSION_BUMP);
        outcomeA.setPrStatus("CREATED");
        outcomeA.setPrUrl("https://example/pr/1");
        scanRunOutcomeRepository.save(outcomeA);

        ScanRunOutcome outcomeB = new ScanRunOutcome();
        outcomeB.setScanRun(runB);
        outcomeB.setIdentifier("b/b");
        outcomeB.setFile("b.nix");
        scanRunOutcomeRepository.save(outcomeB);

        var resultsForRunA = scanRunOutcomeRepository.findByScanRunId(runA.getId());

        assertThat(resultsForRunA).hasSize(1);
        assertThat(resultsForRunA.get(0).getIdentifier()).isEqualTo("a/a");
    }

    @Test
    void nullableFieldsRoundTripAsNull() {
        ScanRun run = persistScanRun();

        ScanRunOutcome outcome = new ScanRunOutcome();
        outcome.setScanRun(run);
        outcome.setIdentifier("c/c");
        outcome.setFile("c.nix");
        // updateKind/prStatus/prUrl deliberately left null - a no-op candidate.
        Long id = scanRunOutcomeRepository.save(outcome).getId();

        ScanRunOutcome reloaded = scanRunOutcomeRepository.findById(id).orElseThrow();

        assertThat(reloaded.getUpdateKind()).isNull();
        assertThat(reloaded.getPrStatus()).isNull();
        assertThat(reloaded.getPrUrl()).isNull();
    }

    private ScanRun persistScanRun() {
        ScanRun run = new ScanRun();
        run.setStartedAt(Instant.now());
        run.setFinishedAt(Instant.now());
        run.setCandidatesFound(1);
        run.setPrsOpened(0);
        return scanRunRepository.save(run);
    }
}
