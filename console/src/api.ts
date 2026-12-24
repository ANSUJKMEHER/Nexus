export interface CoreSummary {
  confirmedReservations: number;
  cancelledReservations: number;
  openIncidents: number;
  pendingOutboxEvents: number;
  pendingInboundMessages: number;
  quarantinedInboundMessages: number;
  activeHolds: number;
  capturedAt: string;
}

export interface PropertyDto {
  id: string;
  code: string;
  name: string;
  city: string;
  timezone: string;
  currency: string;
}

export interface InventoryView {
  id: string;
  propertyId: string;
  roomTypeId: string;
  roomTypeCode: string;
  stayDate: string;
  totalSellable: number;
  confirmedDirect: number;
  confirmedChannel: number;
  heldQty: number;
  overbookingLimit: number;
  availableQty: number;
  physicalNetQty: number;
  minLos: number;
  stopSell: boolean;
  version: number;
}

export interface ReservationView {
  id: string;
  confirmationCode: string;
  source: string;
  guestRef: string;
  status: string;
  version: number;
  totalMinor: number;
  currency: string;
  createdAt: string;
}

export interface IncidentView {
  id: string;
  reservationId: string | null;
  roomTypeId: string | null;
  stayDate: string | null;
  incidentType: string;
  deficitQty: number;
  status: string;
  resolutionType: string | null;
  resolutionNote: string | null;
  createdAt: string;
}

export interface ChannelHealthView {
  channelCode: string;
  circuitState: string;
  synced: number;
  pending: number;
  retrying: number;
  dead: number;
  maxVersionLag: number;
}

export interface DeadLetterView {
  id: string;
  channelCode: string;
  roomTypeId: string | null;
  stayDate: string | null;
  targetVersion: number | null;
  reasonCode: string;
  errorMessage: string | null;
  status: string;
  createdAt: string;
}

export interface FaultProfile {
  offline: boolean;
  latencyMs: number;
  errorRate: number;
}

export interface InboundMessageView {
  id: string;
  channelCode: string;
  externalEventId: string;
  externalReservationId: string;
  externalRevision: number;
  eventType: string;
  status: string;
  errorReason: string | null;
  receivedAt: string;
}

export interface ReconciliationRunView {
  id: string;
  channelCode: string;
  status: string;
  checkedCount: number;
  driftCount: number;
  repairedCount: number;
  errorMessage: string | null;
  startedAt: string;
  finishedAt: string | null;
}

export interface RateDayView {
  id: string;
  roomTypeId: string;
  roomTypeCode: string;
  ratePlanId: string;
  ratePlanCode: string;
  stayDate: string;
  priceMinor: number;
  currency: string;
}

const CORE = import.meta.env.VITE_CORE_API ?? "/api/core";
const DIST = import.meta.env.VITE_DIST_API ?? "/api/dist";
const SIM = import.meta.env.VITE_SIM_API ?? "/api/sim";

async function jsonFetch<T>(url: string, init?: RequestInit): Promise<T> {
  const res = await fetch(url, {
    headers: { "Content-Type": "application/json", ...(init?.headers ?? {}) },
    ...init,
  });
  if (!res.ok) {
    const text = await res.text().catch(() => res.statusText);
    throw new Error(`${res.status}: ${text}`);
  }
  return res.json() as Promise<T>;
}

export const nexusApi = {
  getCoreSummary: () => jsonFetch<CoreSummary>(`${CORE}/v1/ops/summary`),
  getProperties: () => jsonFetch<PropertyDto[]>(`${CORE}/v1/properties`),
  getAvailability: (propertyId: string, from: string, to: string) =>
    jsonFetch<InventoryView[]>(`${CORE}/v1/properties/${propertyId}/availability?from=${from}&to=${to}`),
  getRates: (propertyId: string, from: string, to: string) =>
    jsonFetch<RateDayView[]>(`${CORE}/v1/properties/${propertyId}/rates?from=${from}&to=${to}`),
  updateRates: (roomTypeId: string, ratePlanId: string, from: string, to: string, priceMinor: number, currency: string) =>
    jsonFetch<RateDayView[]>(`${CORE}/v1/room-types/${roomTypeId}/rates`, {
      method: "PUT",
      body: JSON.stringify({ ratePlanId, from, to, priceMinor, currency }),
    }),
  getReservations: () => jsonFetch<ReservationView[]>(`${CORE}/v1/reservations?limit=25`),
  createQuickBooking: (propertyId: string, roomTypeId: string, stayDate: string) =>
    jsonFetch<ReservationView>(`${CORE}/v1/reservations`, {
      method: "POST",
      headers: { "Idempotency-Key": crypto.randomUUID() },
      body: JSON.stringify({
        propertyId,
        guestRef: "CONSOLE-DEMO-GUEST",
        currency: "INR",
        lines: [{ roomTypeId, stayDate, qty: 1, unitPriceMinor: 850000, currency: "INR" }],
      }),
    }),
  cancelReservation: (id: string) =>
    jsonFetch<ReservationView>(`${CORE}/v1/reservations/${id}/cancel`, { method: "POST" }),
  getIncidents: () => jsonFetch<IncidentView[]>(`${CORE}/v1/incidents`),
  getInboundMessages: () => jsonFetch<InboundMessageView[]>(`${CORE}/v1/ops/inbound-messages`),
  toggleStopSell: (roomTypeId: string, stayDate: string, stopSell: boolean) =>
    jsonFetch<InventoryView[]>(`${CORE}/v1/room-types/${roomTypeId}/inventory`, {
      method: "PUT",
      body: JSON.stringify({ from: stayDate, to: stayDate, stopSell }),
    }),
  resolveIncident: (id: string, resolutionType: string, note: string) =>
    jsonFetch<IncidentView>(`${CORE}/v1/incidents/${id}/resolve`, {
      method: "POST",
      body: JSON.stringify({ resolutionType, note, resolvedBy: "ops-console" }),
    }),
  getChannelHealth: () => jsonFetch<ChannelHealthView[]>(`${DIST}/v1/channels/health`),
  getReconciliations: () => jsonFetch<ReconciliationRunView[]>(`${DIST}/v1/reconciliations`),
  getDeadLetters: () => jsonFetch<DeadLetterView[]>(`${DIST}/v1/dead-letters`),
  replayDeadLetter: (id: string) =>
    jsonFetch(`${DIST}/v1/admin/dead-letters/${id}/replay?actor=ops-console`, { method: "POST" }),
  triggerReconciliation: (channelCode: string) =>
    jsonFetch(`${DIST}/v1/reconciliations/trigger?channelCode=${channelCode}`, { method: "POST" }),
  getFaults: () => jsonFetch<Record<string, FaultProfile>>(`${SIM}/v1/sim/faults`),
  updateFaults: (channelCode: string, patch: Partial<FaultProfile>) =>
    jsonFetch<FaultProfile>(`${SIM}/v1/sim/faults/${channelCode}`, {
      method: "PUT",
      body: JSON.stringify(patch),
    }),
  injectDrift: (channelCode: string, roomTypeId: string, stayDate: string, corruptAvailable: number) =>
    jsonFetch(`${SIM}/v1/sim/drift`, {
      method: "POST",
      body: JSON.stringify({ channelCode, roomTypeId, stayDate, corruptAvailable }),
    }),
  emitScenario: (channelCode: string, scenario: string, qty = 1) =>
    jsonFetch(`${SIM}/v1/sim/webhooks/scenario`, {
      method: "POST",
      body: JSON.stringify({ channelCode, scenario, qty }),
    }),
};
