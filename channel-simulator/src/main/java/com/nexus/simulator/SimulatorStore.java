package com.nexus.simulator;

import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory stateful store representing the external OTA inventory caches and fault toggles.
 */
@Component
public class SimulatorStore {
    public record StateKey(String channelCode, UUID roomTypeId, LocalDate stayDate) {}
    public record ChannelInventory(int available, boolean stopSell, Long version) {}

    public static final class FaultProfile {
        public volatile boolean offline = false;
        public volatile int latencyMs = 0;
        public volatile double errorRate = 0.0;

        public FaultProfile() {}
        public FaultProfile(boolean offline, int latencyMs, double errorRate) {
            this.offline = offline;
            this.latencyMs = latencyMs;
            this.errorRate = errorRate;
        }
    }

    private final Map<StateKey, ChannelInventory> inventory = new ConcurrentHashMap<>();
    private final Map<String, FaultProfile> faults = new ConcurrentHashMap<>(Map.of(
            "CHANNEL_A", new FaultProfile(false, 25, 0.0),
            "CHANNEL_B", new FaultProfile(false, 60, 0.0),
            "CHANNEL_C", new FaultProfile(false, 180, 0.15)
    ));

    /**
     * Channel A enforces monotonic version fencing (rejects stale updates silently).
     */
    public boolean putVersioned(String channelCode, UUID roomTypeId, LocalDate stayDate,
                                int available, boolean stopSell, long version) {
        StateKey key = new StateKey(channelCode, roomTypeId, stayDate);
        final boolean[] accepted = {false};
        inventory.compute(key, (k, existing) -> {
            if (existing == null || existing.version() == null || version >= existing.version()) {
                accepted[0] = true;
                return new ChannelInventory(available, stopSell, version);
            }
            return existing; // Ignore stale version!
        });
        return accepted[0];
    }

    /**
     * Channel B ignores versions completely — simulating legacy OTAs where worker single-flight & reconciliation matter!
     */
    public void putBlind(String channelCode, UUID roomTypeId, LocalDate stayDate,
                         int available, boolean stopSell) {
        inventory.put(new StateKey(channelCode, roomTypeId, stayDate),
                new ChannelInventory(available, stopSell, null));
    }

    public ChannelInventory getState(String channelCode, UUID roomTypeId, LocalDate stayDate) {
        return inventory.getOrDefault(new StateKey(channelCode, roomTypeId, stayDate),
                new ChannelInventory(0, false, 0L));
    }

    public Map<StateKey, ChannelInventory> allStates() {
        return inventory;
    }

    public FaultProfile getFaults(String channelCode) {
        return faults.computeIfAbsent(channelCode.toUpperCase(), c -> new FaultProfile());
    }

    public Map<String, FaultProfile> allFaults() {
        return faults;
    }
}
