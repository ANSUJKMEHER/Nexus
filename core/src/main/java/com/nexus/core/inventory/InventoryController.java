package com.nexus.core.inventory;

import com.nexus.core.common.NexusException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

@RestController
public class InventoryController {
    private final InventoryService service;
    private final String internalToken;

    public InventoryController(InventoryService service,
                               @Value("${nexus.internal-token}") String internalToken) {
        this.service = service;
        this.internalToken = internalToken;
    }

    public record InventoryView(
            UUID id, UUID propertyId, UUID roomTypeId, String roomTypeCode, LocalDate stayDate,
            int totalSellable, int confirmedDirect, int confirmedChannel, int heldQty,
            int overbookingLimit, int availableQty, int physicalNetQty, int minLos, boolean stopSell, long version
    ) {
        static InventoryView from(InventoryDayRow r) {
            return new InventoryView(r.id(), r.propertyId(), r.roomTypeId(), r.roomTypeCode(), r.stayDate(),
                    r.totalSellable(), r.confirmedDirect(), r.confirmedChannel(), r.heldQty(),
                    r.overbookingLimit(), r.availableQty(), r.physicalNetQty(), r.minLos(), r.stopSell(), r.version());
        }
    }

    public record HoldRequest(
            @NotNull UUID propertyId,
            @NotEmpty List<@Valid HoldLineReq> lines,
            @Min(10) Integer ttlSeconds
    ) {}
    public record HoldLineReq(@NotNull UUID roomTypeId, @NotNull LocalDate stayDate, @Min(1) int qty) {}

    public record BulkUpdateReq(
            @NotNull LocalDate from,
            @NotNull LocalDate to,
            @Min(0) Integer totalSellable,
            @Min(0) Integer overbookingLimit,
            @Min(1) Integer minLos,
            Boolean stopSell
    ) {}

    @GetMapping("/v1/properties/{propertyId}/availability")
    public List<InventoryView> getAvailability(
            @PathVariable UUID propertyId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return service.getAvailability(propertyId, from, to).stream().map(InventoryView::from).toList();
    }

    @PutMapping("/v1/room-types/{roomTypeId}/inventory")
    public ResponseEntity<List<InventoryView>> updateInventory(
            @PathVariable UUID roomTypeId,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @Valid @RequestBody BulkUpdateReq req) {
        Long expectedVersion = parseEtag(ifMatch);
        List<InventoryView> result = service.bulkUpdateInventory(roomTypeId,
                        new InventoryService.BulkInventoryUpdate(req.from(), req.to(),
                                req.totalSellable(), req.overbookingLimit(), req.minLos(), req.stopSell()),
                        expectedVersion)
                .stream().map(InventoryView::from).toList();
        ResponseEntity.BodyBuilder builder = ResponseEntity.ok();
        if (result.size() == 1) {
            builder.eTag("\"" + result.getFirst().version() + "\"");
        }
        return builder.body(result);
    }

    @PostMapping("/v1/holds")
    public ResponseEntity<InventoryService.HoldCreated> createHold(@Valid @RequestBody HoldRequest req) {
        List<InventoryService.NightDemand> lines = req.lines().stream()
                .map(l -> new InventoryService.NightDemand(l.roomTypeId(), l.stayDate(), l.qty()))
                .toList();
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(service.createHold(req.propertyId(), lines, req.ttlSeconds()));
    }

    @DeleteMapping("/v1/holds/{holdId}")
    public ResponseEntity<Void> releaseHold(@PathVariable UUID holdId) {
        service.releaseHold(holdId);
        return ResponseEntity.noContent().build();
    }

    /**
     * Internal authenticated endpoint consumed strictly by Distribution Worker reconciliation.
     * Enforces schema isolation (distribution never reads core.* tables directly).
     */
    @GetMapping("/internal/v1/inventory-snapshot")
    public List<InventoryView> internalSnapshot(
            @RequestHeader(value = "X-Internal-Token", required = false) String token,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        if (token == null || !java.security.MessageDigest.isEqual(
                token.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                internalToken.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
            throw NexusException.unauthorized("INVALID_INTERNAL_TOKEN", "Missing or invalid X-Internal-Token");
        }
        LocalDate start = from != null ? from : LocalDate.now();
        LocalDate end = to != null ? to : start.plusDays(14);
        return service.getSnapshot(start, end).stream().map(InventoryView::from).toList();
    }

    private static Long parseEtag(String ifMatch) {
        if (ifMatch == null || ifMatch.isBlank()) return null;
        String clean = ifMatch.replace("\"", "").replace("W/", "").trim();
        try {
            return Long.parseLong(clean);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
