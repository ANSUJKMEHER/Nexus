package com.nexus.core.inventory;

import com.nexus.contracts.RateChangedEvent;
import com.nexus.core.common.NexusException;
import com.nexus.core.outbox.OutboxWriter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Completes the full hospitality ARI trio (Availability, Rates & Inventory)
 * with integer minor-unit pricing (no floating-point currency bugs).
 */
@RestController
@RequestMapping("/v1")
public class RateController {
    private final JdbcClient jdbc;
    private final OutboxWriter outbox;
    private final Clock clock;

    public RateController(JdbcClient jdbc, OutboxWriter outbox, Clock clock) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.clock = clock;
    }

    public record RateDayView(UUID id, UUID roomTypeId, String roomTypeCode, UUID ratePlanId,
                              String ratePlanCode, LocalDate stayDate, long priceMinor, String currency) {}

    public record BulkRateUpdateReq(
            @NotNull UUID ratePlanId,
            @NotNull LocalDate from,
            @NotNull LocalDate to,
            @Min(0) long priceMinor,
            String currency
    ) {}

    @GetMapping("/properties/{propertyId}/rates")
    public List<RateDayView> listRates(
            @PathVariable UUID propertyId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        if (to.isBefore(from) || from.plusDays(90).isBefore(to)) {
            throw NexusException.unprocessable("INVALID_DATE_RANGE", "Date range must be valid and <= 90 days.");
        }
        return jdbc.sql("""
                SELECT rd.id, rd.room_type_id, rt.code AS room_type_code, rd.rate_plan_id,
                       rp.code AS rate_plan_code, rd.stay_date, rd.price_minor, rd.currency
                FROM core.rate_day rd
                JOIN core.room_type rt ON rt.id = rd.room_type_id
                JOIN core.rate_plan rp ON rp.id = rd.rate_plan_id
                WHERE rt.property_id = :pid AND rd.stay_date BETWEEN :from AND :to
                ORDER BY rt.code, rp.code, rd.stay_date
                """)
                .param("pid", propertyId)
                .param("from", Date.valueOf(from))
                .param("to", Date.valueOf(to))
                .query(this::mapRow)
                .list();
    }

    @PutMapping("/room-types/{roomTypeId}/rates")
    @Transactional
    public List<RateDayView> bulkUpdateRates(
            @PathVariable UUID roomTypeId,
            @Valid @RequestBody BulkRateUpdateReq req) {
        if (req.to().isBefore(req.from()) || req.from().plusDays(180).isBefore(req.to())) {
            throw NexusException.unprocessable("INVALID_DATE_RANGE", "Update range must be valid and <= 180 days.");
        }
        var meta = jdbc.sql("""
                SELECT rt.code AS rt_code, p.currency AS prop_cur, p.id::text AS prop_id
                FROM core.room_type rt
                JOIN core.property p ON p.id = rt.property_id
                WHERE rt.id = :rtId
                """)
                .param("rtId", roomTypeId)
                .query((rs, i) -> new String[]{rs.getString("rt_code"), rs.getString("prop_cur").trim(), rs.getString("prop_id")})
                .optional()
                .orElseThrow(() -> NexusException.notFound("ROOM_TYPE_NOT_FOUND", "Unknown room type: " + roomTypeId));
        UUID propertyId = UUID.fromString(meta[2]);

        String rpCode = jdbc.sql("SELECT code FROM core.rate_plan WHERE id = :rpId")
                .param("rpId", req.ratePlanId())
                .query(String.class)
                .optional()
                .orElseThrow(() -> NexusException.notFound("RATE_PLAN_NOT_FOUND", "Unknown rate plan: " + req.ratePlanId()));

        String currency = (req.currency() != null && !req.currency().isBlank()) ? req.currency().toUpperCase() : meta[1];
        List<RateDayView> out = new ArrayList<>();
        for (LocalDate date : req.from().datesUntil(req.to().plusDays(1)).toList()) {
            UUID id = jdbc.sql("""
                    INSERT INTO core.rate_day (id, room_type_id, rate_plan_id, stay_date, price_minor, currency, updated_at)
                    VALUES (:id, :rtId, :rpId, :d, :price, :cur, :now)
                    ON CONFLICT (room_type_id, rate_plan_id, stay_date) DO UPDATE
                    SET price_minor = EXCLUDED.price_minor,
                        currency = EXCLUDED.currency,
                        updated_at = EXCLUDED.updated_at
                    RETURNING id
                    """)
                    .param("id", UUID.randomUUID())
                    .param("rtId", roomTypeId)
                    .param("rpId", req.ratePlanId())
                    .param("d", Date.valueOf(date))
                    .param("price", req.priceMinor())
                    .param("cur", currency)
                    .param("now", Timestamp.from(clock.instant()))
                    .query(UUID.class)
                    .single();
            out.add(new RateDayView(id, roomTypeId, meta[0], req.ratePlanId(), rpCode, date, req.priceMinor(), currency));
            outbox.enqueueRateChanged(new RateChangedEvent(
                    propertyId, roomTypeId, req.ratePlanId(), date, req.priceMinor(), currency, "MANUAL_RATE_UPDATE"));
        }
        return out;
    }

    private RateDayView mapRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new RateDayView(
                rs.getObject("id", UUID.class),
                rs.getObject("room_type_id", UUID.class),
                rs.getString("room_type_code"),
                rs.getObject("rate_plan_id", UUID.class),
                rs.getString("rate_plan_code"),
                rs.getDate("stay_date").toLocalDate(),
                rs.getLong("price_minor"),
                rs.getString("currency").trim());
    }
}
