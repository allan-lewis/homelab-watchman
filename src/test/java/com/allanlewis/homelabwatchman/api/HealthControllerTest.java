package com.allanlewis.homelabwatchman.api;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

@WebMvcTest(HealthController.class)
@ActiveProfiles("server")
class HealthControllerTest {

    @Autowired
    private MockMvcTester mvc;

    @Test
    void healthReturnsOk() {
        mvc.get().uri("/api/health")
                .assertThat().hasStatusOk()
                .bodyJson().extractingPath("$.status").isEqualTo("ok");
    }
}
