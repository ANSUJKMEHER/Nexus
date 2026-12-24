package com.nexus.core.catalog;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/v1")
public class CatalogController {
    private final JdbcClient jdbc;

    public CatalogController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record PropertyDto(UUID id, String code, String name, String city, String timezone, String currency) {}
    public record RoomTypeDto(UUID id, UUID propertyId, String code, String name, int baseCapacity, int defaultSupply) {}
    public record ChannelDto(UUID id, String code, String name, String adapterType, boolean active) {}

    @GetMapping("/properties")
    public List<PropertyDto> listProperties() {
        return jdbc.sql("SELECT id, code, name, city, timezone, currency FROM core.property ORDER BY code")
                .query((rs, i) -> new PropertyDto(
                        rs.getObject("id", UUID.class),
                        rs.getString("code"),
                        rs.getString("name"),
                        rs.getString("city"),
                        rs.getString("timezone"),
                        rs.getString("currency").trim()))
                .list();
    }

    @GetMapping("/properties/{propertyId}/room-types")
    public List<RoomTypeDto> listRoomTypes(@PathVariable UUID propertyId) {
        return jdbc.sql("""
                SELECT id, property_id, code, name, base_capacity, default_supply
                FROM core.room_type WHERE property_id = :pid ORDER BY code
                """)
                .param("pid", propertyId)
                .query((rs, i) -> new RoomTypeDto(
                        rs.getObject("id", UUID.class),
                        rs.getObject("property_id", UUID.class),
                        rs.getString("code"),
                        rs.getString("name"),
                        rs.getInt("base_capacity"),
                        rs.getInt("default_supply")))
                .list();
    }

    @GetMapping("/channels")
    public List<ChannelDto> listChannels() {
        return jdbc.sql("SELECT id, code, name, adapter_type, active FROM core.channel ORDER BY code")
                .query((rs, i) -> new ChannelDto(
                        rs.getObject("id", UUID.class),
                        rs.getString("code"),
                        rs.getString("name"),
                        rs.getString("adapter_type"),
                        rs.getBoolean("active")))
                .list();
    }
}
