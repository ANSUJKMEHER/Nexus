import type {
  ChannelHealthView,
  CoreSummary,
  DeadLetterView,
  FaultProfile,
  InboundMessageView,
  IncidentView,
  InventoryView,
  RateDayView,
  ReconciliationRunView,
  ReservationView,
} from "./api";

const DEMO_PROP = "11111111-1111-1111-1111-111111111111";
const DEMO_RT_DLX = "aaaaaaaa-0000-0000-0000-000000000001";
const DEMO_RT_STE = "aaaaaaaa-0000-0000-0000-000000000002";
const DEMO_RP = "bbbbbbbb-0000-0000-0000-000000000001";

function iso(offsetDays: number): string {
  const d = new Date();
  d.setDate(d.getDate() + offsetDays);
  return d.toISOString().slice(0, 10);
}

export interface DemoState {
  summary: CoreSummary;
  inventory: InventoryView[];
  rates: RateDayView[];
  reservations: ReservationView[];
  health: ChannelHealthView[];
  incidents: IncidentView[];
  inbound: InboundMessageView[];
  dlq: DeadLetterView[];
  reconciliations: ReconciliationRunView[];
  faults: Record<string, FaultProfile>;
}

export function createInitialDemoState(): DemoState {
  const inventory: InventoryView[] = [0, 1, 2, 3, 4, 5, 6].flatMap((day) => {
    const dlxDirect = day === 1 ? 6 : Math.max(0, 4 - (day % 3));
    const dlxOta = day === 1 ? 3 : 2;
    const dlxHeld = day === 2 ? 1 : 0;
    const steDirect = day === 0 ? 3 : 1;
    const steOta = day === 1 ? 4 : 1;
    return [
      {
        id: `demo-dlx-${day}`,
        propertyId: DEMO_PROP,
        roomTypeId: DEMO_RT_DLX,
        roomTypeCode: "DLX-KING",
        stayDate: iso(day),
        totalSellable: 10,
        confirmedDirect: dlxDirect,
        confirmedChannel: dlxOta,
        heldQty: dlxHeld,
        overbookingLimit: 0,
        availableQty: 10 - dlxDirect - dlxOta - dlxHeld,
        physicalNetQty: 10 - dlxDirect - dlxOta,
        minLos: day === 5 ? 2 : 1,
        stopSell: false,
        version: 12 + day,
      },
      {
        id: `demo-ste-${day}`,
        propertyId: DEMO_PROP,
        roomTypeId: DEMO_RT_STE,
        roomTypeCode: "EXEC-STE",
        stayDate: iso(day),
        totalSellable: 5,
        confirmedDirect: steDirect,
        confirmedChannel: steOta,
        heldQty: 0,
        overbookingLimit: 0,
        availableQty: 5 - steDirect - steOta,
        physicalNetQty: 5 - steDirect - steOta,
        minLos: 1,
        stopSell: day === 1 && steDirect + steOta >= 5,
        version: 7 + day,
      },
    ];
  });

  const rates: RateDayView[] = [0, 1, 2, 3, 4, 5, 6].flatMap((day) => [
    {
      id: `rate-dlx-${day}`,
      roomTypeId: DEMO_RT_DLX,
      roomTypeCode: "DLX-KING",
      ratePlanId: DEMO_RP,
      ratePlanCode: "BAR",
      stayDate: iso(day),
      priceMinor: day >= 5 ? 990000 : 850000,
      currency: "INR",
    },
    {
      id: `rate-ste-${day}`,
      roomTypeId: DEMO_RT_STE,
      roomTypeCode: "EXEC-STE",
      ratePlanId: DEMO_RP,
      ratePlanCode: "BAR",
      stayDate: iso(day),
      priceMinor: 1550000,
      currency: "INR",
    },
  ]);

  const now = new Date().toISOString();
  return {
    summary: {
      confirmedReservations: 24,
      cancelledReservations: 3,
      openIncidents: 1,
      pendingOutboxEvents: 2,
      pendingInboundMessages: 0,
      quarantinedInboundMessages: 0,
      activeHolds: 1,
      capturedAt: now,
    },
    inventory,
    rates,
    reservations: [
      {
        id: "demo-res-1",
        confirmationCode: "NX-84K2M9QP",
        source: "DIRECT",
        guestRef: "DEMO-GUEST-BLR",
        status: "CONFIRMED",
        version: 1,
        totalMinor: 850000,
        currency: "INR",
        createdAt: now,
      },
      {
        id: "demo-res-2",
        confirmationCode: "NX-37T9P1VR",
        source: "CHANNEL",
        guestRef: "CHANNEL_B-OTA",
        status: "CONFIRMED",
        version: 1,
        totalMinor: 1550000,
        currency: "INR",
        createdAt: now,
      },
      {
        id: "demo-res-3",
        confirmationCode: "NX-12A4C7XY",
        source: "CHANNEL",
        guestRef: "CHANNEL_A-OTA",
        status: "CANCELLED",
        version: 2,
        totalMinor: 850000,
        currency: "INR",
        createdAt: now,
      },
    ],
    health: [
      { channelCode: "CHANNEL_A", circuitState: "CLOSED", synced: 42, pending: 1, retrying: 0, dead: 0, maxVersionLag: 1 },
      { channelCode: "CHANNEL_B", circuitState: "OPEN", synced: 35, pending: 4, retrying: 3, dead: 1, maxVersionLag: 5 },
      { channelCode: "CHANNEL_C", circuitState: "CLOSED", synced: 40, pending: 2, retrying: 1, dead: 0, maxVersionLag: 2 },
    ],
    incidents: [
      {
        id: "demo-inc-1",
        reservationId: "demo-res-2",
        roomTypeId: DEMO_RT_STE,
        stayDate: iso(1),
        incidentType: "OVERSELL",
        deficitQty: 1,
        status: "OPEN",
        resolutionType: null,
        resolutionNote: null,
        createdAt: now,
      },
    ],
    inbound: [
      {
        id: "demo-in-1",
        channelCode: "CHANNEL_A",
        externalEventId: "EVT-C-9921",
        externalReservationId: "OTA-7F3A19BC",
        externalRevision: 3,
        eventType: "CANCEL",
        status: "PROCESSED",
        errorReason: "Created cancel tombstone (no inventory delta applied)",
        receivedAt: now,
      },
      {
        id: "demo-in-2",
        channelCode: "CHANNEL_A",
        externalEventId: "EVT-A-9921",
        externalReservationId: "OTA-7F3A19BC",
        externalRevision: 1,
        eventType: "CREATE",
        status: "STALE_IGNORED",
        errorReason: null,
        receivedAt: now,
      },
      {
        id: "demo-in-3",
        channelCode: "CHANNEL_B",
        externalEventId: "EVT-B-4402",
        externalReservationId: "OTA-39D811AF",
        externalRevision: 1,
        eventType: "CREATE",
        status: "PROCESSED",
        errorReason: "Force-accepted; triggered STOP_SELL",
        receivedAt: now,
      },
    ],
    dlq: [
      {
        id: "demo-dlq-1",
        channelCode: "CHANNEL_B",
        roomTypeId: DEMO_RT_DLX,
        stayDate: iso(1),
        targetVersion: 14,
        reasonCode: "NON_RETRYABLE",
        errorMessage: "400 Bad Request: unmapped legacy rate_code",
        status: "OPEN",
        createdAt: now,
      },
    ],
    reconciliations: [
      {
        id: "demo-rec-1",
        channelCode: "CHANNEL_B",
        status: "COMPLETED",
        checkedCount: 45,
        driftCount: 42,
        repairedCount: 42,
        errorMessage: null,
        startedAt: now,
        finishedAt: now,
      },
    ],
    faults: {
      CHANNEL_A: { offline: false, latencyMs: 25, errorRate: 0.0 },
      CHANNEL_B: { offline: true, latencyMs: 60, errorRate: 0.25 },
      CHANNEL_C: { offline: false, latencyMs: 180, errorRate: 0.15 },
    },
  };
}
