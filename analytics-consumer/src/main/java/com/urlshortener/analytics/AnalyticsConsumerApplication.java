package com.urlshortener.analytics;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

// @EnableScheduling was here but nothing in the consumer is @Scheduled.
// Re-add it if a scheduled job is introduced.
@SpringBootApplication
public class AnalyticsConsumerApplication {

    public static void main(String[] args) {
        SpringApplication.run(AnalyticsConsumerApplication.class, args);
    }
}
