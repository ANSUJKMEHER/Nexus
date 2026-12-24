-- Deterministic seed data for local dev, demos, and k6 benchmarks
INSERT INTO core.property (id, code, name, city, timezone, currency) VALUES
    ('11111111-1111-1111-1111-111111111111', 'BLR-GRAND', 'Nexus Grand Bengaluru', 'Bengaluru', 'Asia/Kolkata', 'INR'),
    ('22222222-2222-2222-2222-222222222222', 'PAR-RIV', 'Nexus Riviera Nice', 'Nice', 'Europe/Paris', 'EUR')
ON CONFLICT (code) DO NOTHING;

INSERT INTO core.room_type (id, property_id, code, name, base_capacity, default_supply) VALUES
    ('aaaaaaaa-0000-0000-0000-000000000001', '11111111-1111-1111-1111-111111111111', 'DLX-KING', 'Deluxe King Room', 2, 10),
    ('aaaaaaaa-0000-0000-0000-000000000002', '11111111-1111-1111-1111-111111111111', 'EXEC-STE', 'Executive Suite', 3, 5),
    ('aaaaaaaa-0000-0000-0000-000000000003', '22222222-2222-2222-2222-222222222222', 'SEA-VIEW', 'Sea View Terrace', 2, 8)
ON CONFLICT (property_id, code) DO NOTHING;

INSERT INTO core.rate_plan (id, property_id, code, name, refundable) VALUES
    ('bbbbbbbb-0000-0000-0000-000000000001', '11111111-1111-1111-1111-111111111111', 'BAR', 'Best Available Rate', TRUE),
    ('bbbbbbbb-0000-0000-0000-000000000002', '22222222-2222-2222-2222-222222222222', 'BAR', 'Best Available Rate', TRUE)
ON CONFLICT (property_id, code) DO NOTHING;

INSERT INTO core.channel (id, code, name, adapter_type, active) VALUES
    ('cccccccc-0000-0000-0000-000000000001', 'CHANNEL_A', 'AeroStay (Modern Versioned REST)', 'VERSIONED_JSON', TRUE),
    ('cccccccc-0000-0000-0000-000000000002', 'CHANNEL_B', 'LegacyTrips (Version-Blind Rate-Limited)', 'LEGACY_SNAKE_JSON', TRUE),
    ('cccccccc-0000-0000-0000-000000000003', 'CHANNEL_C', 'FlashBeds (Flaky High-Latency)', 'FLAKY_JSON', TRUE)
ON CONFLICT (code) DO NOTHING;

INSERT INTO core.channel_mapping (id, channel_id, property_id, room_type_id, rate_plan_id, external_room_code, external_rate_code) VALUES
    ('dddddddd-0000-0000-0000-000000000001', 'cccccccc-0000-0000-0000-000000000001', '11111111-1111-1111-1111-111111111111', 'aaaaaaaa-0000-0000-0000-000000000001', 'bbbbbbbb-0000-0000-0000-000000000001', 'A-BLR-DLX', 'A-BAR'),
    ('dddddddd-0000-0000-0000-000000000002', 'cccccccc-0000-0000-0000-000000000002', '11111111-1111-1111-1111-111111111111', 'aaaaaaaa-0000-0000-0000-000000000001', 'bbbbbbbb-0000-0000-0000-000000000001', 'B_BLR_KING', 'B_STD'),
    ('dddddddd-0000-0000-0000-000000000003', 'cccccccc-0000-0000-0000-000000000003', '11111111-1111-1111-1111-111111111111', 'aaaaaaaa-0000-0000-0000-000000000001', 'bbbbbbbb-0000-0000-0000-000000000001', 'C-101-DLX', 'C-FLEX'),
    ('dddddddd-0000-0000-0000-000000000004', 'cccccccc-0000-0000-0000-000000000001', '11111111-1111-1111-1111-111111111111', 'aaaaaaaa-0000-0000-0000-000000000002', 'bbbbbbbb-0000-0000-0000-000000000001', 'A-BLR-STE', 'A-BAR'),
    ('dddddddd-0000-0000-0000-000000000005', 'cccccccc-0000-0000-0000-000000000002', '11111111-1111-1111-1111-111111111111', 'aaaaaaaa-0000-0000-0000-000000000002', 'bbbbbbbb-0000-0000-0000-000000000001', 'B_BLR_STE', 'B_STD'),
    ('dddddddd-0000-0000-0000-000000000006', 'cccccccc-0000-0000-0000-000000000003', '11111111-1111-1111-1111-111111111111', 'aaaaaaaa-0000-0000-0000-000000000002', 'bbbbbbbb-0000-0000-0000-000000000001', 'C-102-STE', 'C-FLEX'),
    ('dddddddd-0000-0000-0000-000000000007', 'cccccccc-0000-0000-0000-000000000001', '22222222-2222-2222-2222-222222222222', 'aaaaaaaa-0000-0000-0000-000000000003', 'bbbbbbbb-0000-0000-0000-000000000002', 'A-NCE-SEA', 'A-BAR')
ON CONFLICT DO NOTHING;

-- Provision 90-day ARI horizon starting from CURRENT_DATE
INSERT INTO core.inventory_day (id, room_type_id, stay_date, total_sellable, confirmed_direct, confirmed_channel, held_qty, overbooking_limit, min_los, stop_sell, version)
SELECT
    gen_random_uuid(),
    rt.id,
    (CURRENT_DATE + g.day_offset)::date,
    rt.default_supply,
    0, 0, 0, 0, 1, FALSE, 1
FROM core.room_type rt
CROSS JOIN generate_series(0, 89) AS g(day_offset)
ON CONFLICT (room_type_id, stay_date) DO NOTHING;

INSERT INTO core.rate_day (id, room_type_id, rate_plan_id, stay_date, price_minor, currency)
SELECT
    gen_random_uuid(),
    rt.id,
    rp.id,
    (CURRENT_DATE + g.day_offset)::date,
    CASE rt.code
        WHEN 'DLX-KING' THEN 850000
        WHEN 'EXEC-STE' THEN 1550000
        ELSE 24000
    END,
    p.currency
FROM core.room_type rt
JOIN core.property p ON p.id = rt.property_id
JOIN core.rate_plan rp ON rp.property_id = p.id
CROSS JOIN generate_series(0, 89) AS g(day_offset)
ON CONFLICT (room_type_id, rate_plan_id, stay_date) DO NOTHING;
