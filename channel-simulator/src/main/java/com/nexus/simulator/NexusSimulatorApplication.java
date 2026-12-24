package com.nexus.simulator;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.web.client.RestClient;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@SpringBootApplication
public class NexusSimulatorApplication {
    public static void main(String[] args) {
        SpringApplication.run(NexusSimulatorApplication.class, args);
    }

    @Bean
    RestClient restClient() {
        return RestClient.create();
    }

    @Bean
    WebMvcConfigurer corsConfigurer(@Value("${nexus.sim.cors.allowed-origins:http://localhost:5173}") String origins) {
        return new WebMvcConfigurer() {
            @Override
            public void addCorsMappings(CorsRegistry registry) {
                registry.addMapping("/**")
                        .allowedOrigins(origins.split(","))
                        .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS");
            }
        };
    }
}
