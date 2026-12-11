package com.allanlewis.homelabwatchman.persist;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ScanRunOutcomeRepository extends JpaRepository<ScanRunOutcome, Long> {

    List<ScanRunOutcome> findByScanRunId(Long scanRunId);
}
