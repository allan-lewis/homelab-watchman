package com.allanlewis.homelabwatchman.api;

import com.allanlewis.homelabwatchman.api.dto.HealthDto;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/health")
@Profile("server")
public class HealthController {

    @GetMapping
    public HealthDto health() {
        return new HealthDto("ok", "homelab-watchman");
    }
}
