package com.nexus.core.ingestion;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Separated from ChannelIngestionService so integration tests can invoke processPendingMessages()
 * deterministically with nexus.scheduling.enabled=false and zero background-thread races.
 */
@Component
@ConditionalOnProperty(name = "nexus.scheduling.enabled", havingValue = "true", matchIfMissing = true)
public class ChannelIngestionScheduler {
    private final ChannelIngestionService ingestion;

    public ChannelIngestionScheduler(ChannelIngestionService ingestion) {
        this.ingestion = ingestion;
    }

    @Scheduled(fixedDelayString = "${nexus.ingestion.processor-interval-ms:500}")
    public void tick() {
        ingestion.processPendingMessages();
    }
}
