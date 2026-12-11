package com.allanlewis.homelabwatchman.persist;

import com.allanlewis.homelabwatchman.plan.UpdateKind;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;

/**
 * One row per candidate per run (not just the ones with a pending update),
 * matching DependencyStateWriter's full-coverage convention - so run
 * history can show "no-op" outcomes too, not just deltas.
 */
@Entity
public class ScanRunOutcome {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(optional = false)
    @JoinColumn(name = "scan_run_id")
    private ScanRun scanRun;

    private String identifier;
    private String file;

    @Enumerated(EnumType.STRING)
    private UpdateKind updateKind;

    private String prStatus;
    private String prUrl;

    public Long getId() {
        return id;
    }

    public ScanRun getScanRun() {
        return scanRun;
    }

    public void setScanRun(ScanRun scanRun) {
        this.scanRun = scanRun;
    }

    public String getIdentifier() {
        return identifier;
    }

    public void setIdentifier(String identifier) {
        this.identifier = identifier;
    }

    public String getFile() {
        return file;
    }

    public void setFile(String file) {
        this.file = file;
    }

    public UpdateKind getUpdateKind() {
        return updateKind;
    }

    public void setUpdateKind(UpdateKind updateKind) {
        this.updateKind = updateKind;
    }

    public String getPrStatus() {
        return prStatus;
    }

    public void setPrStatus(String prStatus) {
        this.prStatus = prStatus;
    }

    public String getPrUrl() {
        return prUrl;
    }

    public void setPrUrl(String prUrl) {
        this.prUrl = prUrl;
    }
}
