package com.allanlewis.homelabwatchman;

import java.util.Arrays;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;

@SpringBootApplication
public class HomelabWatchmanApplication {

    public static void main(String[] args) {
        new SpringApplicationBuilder(HomelabWatchmanApplication.class)
                .web(isServerProfileActive() ? WebApplicationType.SERVLET : WebApplicationType.NONE)
                .run(args);
    }

    // WebApplicationType must be fixed before SpringApplicationBuilder.run()
    // even starts, which is too early for Spring's own profile resolution to
    // be available - read the raw indicator directly instead.
    private static boolean isServerProfileActive() {
        String profiles = System.getProperty("spring.profiles.active", System.getenv("SPRING_PROFILES_ACTIVE"));
        if (profiles == null) {
            return false;
        }
        return Arrays.stream(profiles.split(",")).map(String::trim).anyMatch("server"::equals);
    }
}
