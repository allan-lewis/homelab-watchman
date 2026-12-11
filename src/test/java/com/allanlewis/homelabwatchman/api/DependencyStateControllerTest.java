package com.allanlewis.homelabwatchman.api;

import static org.mockito.Mockito.when;

import com.allanlewis.homelabwatchman.persist.DependencyState;
import com.allanlewis.homelabwatchman.persist.DependencyStateRepository;
import com.allanlewis.homelabwatchman.plan.UpdateKind;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

@WebMvcTest(DependencyStateController.class)
@ActiveProfiles("server")
class DependencyStateControllerTest {

    @Autowired
    private MockMvcTester mvc;

    @MockitoBean
    private DependencyStateRepository dependencyStateRepository;

    @Test
    void listDependenciesReturnsCurrentState() {
        DependencyState state = new DependencyState();
        state.setIdentifier("a/a");
        state.setFile("a.nix");
        state.setCurrentValue("1.0.0");
        state.setLatestKnownValue("1.1.0");
        state.setUpdateKind(UpdateKind.VERSION_BUMP);
        state.setLastPrUrl("https://example/pr/1");
        state.setLastPrStatus("CREATED");
        state.setLastCheckedAt(Instant.now());
        when(dependencyStateRepository.findAllByOrderByIdentifierAsc()).thenReturn(List.of(state));

        mvc.get().uri("/api/dependencies")
                .assertThat().hasStatusOk()
                .bodyJson().extractingPath("$[0].identifier").isEqualTo("a/a");
    }
}
