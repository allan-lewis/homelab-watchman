package com.allanlewis.homelabwatchman.api;

import com.allanlewis.homelabwatchman.api.dto.DependencyStateDto;
import com.allanlewis.homelabwatchman.persist.DependencyState;
import com.allanlewis.homelabwatchman.persist.DependencyStateRepository;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/dependencies")
@Profile("server")
public class DependencyStateController {

    private final DependencyStateRepository dependencyStateRepository;

    public DependencyStateController(DependencyStateRepository dependencyStateRepository) {
        this.dependencyStateRepository = dependencyStateRepository;
    }

    @GetMapping
    public List<DependencyStateDto> listDependencies() {
        return dependencyStateRepository.findAllByOrderByIdentifierAsc().stream()
                .map(DependencyStateController::toDto)
                .toList();
    }

    private static DependencyStateDto toDto(DependencyState state) {
        return new DependencyStateDto(
                state.getIdentifier(),
                state.getFile(),
                state.getCurrentValue(),
                state.getLatestKnownValue(),
                state.getUpdateKind() != null ? state.getUpdateKind().name() : null,
                state.getLastPrUrl(),
                state.getLastPrStatus(),
                state.getLastCheckedAt());
    }
}
