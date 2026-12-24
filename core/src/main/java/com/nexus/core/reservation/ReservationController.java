package com.nexus.core.reservation;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/v1")
public class ReservationController {
    private final ReservationService service;

    public ReservationController(ReservationService service) {
        this.service = service;
    }

    public record LineReq(@NotNull UUID roomTypeId, UUID ratePlanId, @NotNull LocalDate stayDate,
                          @Min(1) int qty, @Min(0) long unitPriceMinor, String currency) {}

    public record CreateDirectReq(@NotNull UUID propertyId, UUID holdId, @NotBlank String guestRef,
                                  String currency, List<@Valid LineReq> lines) {}

    public record ModifyReq(@NotEmpty List<@Valid LineReq> newLines, Long expectedVersion) {}

    public record ResolveIncidentReq(@NotBlank String resolutionType, String note, String resolvedBy) {}

    @PostMapping("/reservations")
    public ResponseEntity<?> createReservation(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CreateDirectReq req) {
        List<ReservationService.LineInput> lines = req.lines() == null ? null : req.lines().stream()
                .map(l -> new ReservationService.LineInput(l.roomTypeId(), l.ratePlanId(), l.stayDate(),
                        l.qty(), l.unitPriceMinor(), l.currency()))
                .toList();
        var result = service.createDirectReservation(
                new ReservationService.CreateDirectCommand(req.propertyId(), req.holdId(), req.guestRef(), req.currency(), lines),
                idempotencyKey);
        if (result.replayed() && result.rawJson() != null) {
            return ResponseEntity.status(result.httpStatus())
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Idempotency-Replayed", "true")
                    .body(result.rawJson());
        }
        return ResponseEntity.status(result.httpStatus())
                .eTag("\"" + result.reservation().version() + "\"")
                .body(result.reservation());
    }

    @GetMapping("/reservations")
    public List<ReservationService.ReservationView> listReservations(
            @RequestParam(required = false) UUID propertyId,
            @RequestParam(defaultValue = "50") int limit) {
        return service.listReservations(propertyId, limit);
    }

    @GetMapping("/reservations/{id}")
    public ResponseEntity<ReservationService.ReservationView> getReservation(@PathVariable UUID id) {
        var view = service.getReservation(id);
        return ResponseEntity.ok().eTag("\"" + view.version() + "\"").body(view);
    }

    @PostMapping("/reservations/{id}/modify")
    public ResponseEntity<ReservationService.ReservationView> modifyReservation(
            @PathVariable UUID id,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @Valid @RequestBody ModifyReq req) {
        Long expected = req.expectedVersion() != null ? req.expectedVersion() : parseEtag(ifMatch);
        var lines = req.newLines().stream()
                .map(l -> new ReservationService.LineInput(l.roomTypeId(), l.ratePlanId(), l.stayDate(),
                        l.qty(), l.unitPriceMinor(), l.currency()))
                .toList();
        var updated = service.modifyDirectReservation(id, new ReservationService.ModifyCommand(lines, expected));
        return ResponseEntity.ok().eTag("\"" + updated.version() + "\"").body(updated);
    }

    @PostMapping("/reservations/{id}/cancel")
    public ResponseEntity<ReservationService.ReservationView> cancelReservation(@PathVariable UUID id) {
        var updated = service.cancelReservation(id, "DIRECT_API");
        return ResponseEntity.ok().eTag("\"" + updated.version() + "\"").body(updated);
    }

    @GetMapping("/incidents")
    public List<ReservationService.IncidentView> listIncidents(@RequestParam(required = false) String status) {
        return service.listIncidents(status);
    }

    @PostMapping("/incidents/{id}/resolve")
    public ReservationService.IncidentView resolveIncident(
            @PathVariable UUID id,
            @Valid @RequestBody ResolveIncidentReq req) {
        String actor = (req.resolvedBy() == null || req.resolvedBy().isBlank()) ? "ops-admin" : req.resolvedBy();
        return service.resolveIncident(id, req.resolutionType(), req.note(), actor);
    }

    private static Long parseEtag(String ifMatch) {
        if (ifMatch == null || ifMatch.isBlank()) return null;
        try {
            return Long.parseLong(ifMatch.replace("\"", "").replace("W/", "").trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
