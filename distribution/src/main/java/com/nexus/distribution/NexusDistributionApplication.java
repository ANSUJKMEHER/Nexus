package com.nexus.distribution;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class NexusDistributionApplication {
    public static void main(String[] args) {
        SpringApplication.run(NexusDistributionApplication.class, args);
    }
}
