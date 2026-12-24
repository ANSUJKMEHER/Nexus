import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Activity,
  AlertTriangle,
  CalendarDays,
  CheckCircle2,
  Flame,
  RefreshCw,
  Server,
  ShieldAlert,
} from "lucide-react";
import {
  Bar,
  BarChart,
  CartesianGrid,
  ResponsiveContainer,
  Tooltip,
  XAxis,
  YAxis,
} from "recharts";
import { nexusApi, type ChannelHealthView } from "./api";

type TabId = "overview" | "inventory" | "sync" | "incidents" | "chaos";

const TABS: { id: TabId; label: string; icon: typeof Activity }[] = [
  { id: "overview", label: "Overview", icon: Activity },
  { id: "inventory", label: "ARI & Bookings", icon: CalendarDays },
  { id: "sync", label: "Channel Sync", icon: Server },
  { id: "incidents", label: "Incidents & DLQ", icon: ShieldAlert },
  { id: "chaos", label: "Chaos Controls", icon: Flame },
];

const DEMO_PROPERTY_ID = "11111111-1111-1111-1111-111111111111";
const DEMO_ROOM_ID = "aaaaaaaa-0000-0000-0000-000000000001";
const DEMO_RATE_PLAN_ID = "bbbbbbbb-0000-0000-0000-000000000001";

function isoPlusDays(days: number): string {
  const d = new Date();
  d.setDate(d.getDate() + days);
  return d.toISOString().slice(0, 10);
}

export default function App() {
  const [tab, setTab] = useState<TabId>("overview");
  const [feedback, setFeedback] = useState<string | null>(null);
  const [rateInput, setRateInput] = useState<string>("9500");
  const qc = useQueryClient();

  const summary = useQuery({ queryKey: ["summary"], queryFn: nexusApi.getCoreSummary });
  const health = useQuery({ queryKey: ["health"], queryFn: nexusApi.getChannelHealth });
  const availability = useQuery({
    queryKey: ["availability"],
    queryFn: () => nexusApi.getAvailability(DEMO_PROPERTY_ID, isoPlusDays(0), isoPlusDays(6)),
  });
  const rates = useQuery({
    queryKey: ["rates"],
    queryFn: () => nexusApi.getRates(DEMO_PROPERTY_ID, isoPlusDays(0), isoPlusDays(6)),
  });
  const rateByKey = new Map(
    (rates.data ?? []).map((rt) => [`${rt.roomTypeId}:${rt.stayDate}`, rt]),
  );
  const reservations = useQuery({ queryKey: ["reservations"], queryFn: nexusApi.getReservations });
  const incidents = useQuery({ queryKey: ["incidents"], queryFn: nexusApi.getIncidents });
  const inbound = useQuery({ queryKey: ["inbound"], queryFn: nexusApi.getInboundMessages });
  const dlq = useQuery({ queryKey: ["dlq"], queryFn: nexusApi.getDeadLetters });
  const reconciliations = useQuery({ queryKey: ["reconciliations"], queryFn: nexusApi.getReconciliations });
  const faults = useQuery({ queryKey: ["faults"], queryFn: nexusApi.getFaults });

  const updateBarRate = useMutation({
    mutationFn: (majorPrice: number) =>
      nexusApi.updateRates(DEMO_ROOM_ID, DEMO_RATE_PLAN_ID, isoPlusDays(0), isoPlusDays(6), Math.round(majorPrice * 100), "INR"),
    onSuccess: () => {
      notify("Updated 7-day BAR rate and emitted rate.changed.v1 outbox events");
      qc.invalidateQueries({ queryKey: ["rates"] });
    },
    onError: (e: Error) => notify(`Rate update failed: ${e.message}`),
  });

  const toggleStop = useMutation({
    mutationFn: ({ roomTypeId, stayDate, stopSell }: { roomTypeId: string; stayDate: string; stopSell: boolean }) =>
      nexusApi.toggleStopSell(roomTypeId, stayDate, stopSell),
    onSuccess: (_, v) => {
      notify(`${v.stopSell ? "Enabled" : "Cleared"} STOP_SELL for ${v.stayDate}`);
      qc.invalidateQueries({ queryKey: ["availability"] });
    },
  });

  const notify = (msg: string) => {
    setFeedback(msg);
    setTimeout(() => setFeedback(null), 5000);
  };

  const quickBook = useMutation({
    mutationFn: (stayDate: string) => nexusApi.createQuickBooking(DEMO_PROPERTY_ID, DEMO_ROOM_ID, stayDate),
    onSuccess: (res) => {
      notify(`Confirmed direct booking ${res.confirmationCode}`);
      qc.invalidateQueries({ queryKey: ["availability"] });
      qc.invalidateQueries({ queryKey: ["reservations"] });
      qc.invalidateQueries({ queryKey: ["summary"] });
    },
    onError: (e: Error) => notify(`Booking rejected: ${e.message}`),
  });

  const cancelRes = useMutation({
    mutationFn: (id: string) => nexusApi.cancelReservation(id),
    onSuccess: (res) => {
      notify(`Cancelled ${res.confirmationCode}`);
      qc.invalidateQueries();
    },
  });

  const resolveInc = useMutation({
    mutationFn: (id: string) => nexusApi.resolveIncident(id, "ROOM_UPGRADED", "Resolved via Ops Console"),
    onSuccess: () => {
      notify("Incident marked RESOLVED");
      qc.invalidateQueries({ queryKey: ["incidents"] });
      qc.invalidateQueries({ queryKey: ["summary"] });
    },
  });

  const replayDlq = useMutation({
    mutationFn: (id: string) => nexusApi.replayDeadLetter(id),
    onSuccess: () => {
      notify("Dead-letter item re-queued for dispatch");
      qc.invalidateQueries({ queryKey: ["dlq"] });
      qc.invalidateQueries({ queryKey: ["health"] });
    },
  });

  const toggleFault = useMutation({
    mutationFn: ({ ch, patch }: { ch: string; patch: { offline?: boolean; latencyMs?: number; errorRate?: number } }) =>
      nexusApi.updateFaults(ch, patch),
    onSuccess: (_, vars) => {
      notify(`Updated fault profile for ${vars.ch}`);
      qc.invalidateQueries({ queryKey: ["faults"] });
    },
  });

  const reconcile = useMutation({
    mutationFn: (ch: string) => nexusApi.triggerReconciliation(ch),
    onSuccess: (_, ch) => {
      notify(`Reconciliation completed for ${ch}`);
      qc.invalidateQueries({ queryKey: ["health"] });
    },
    onError: (e: Error) => notify(`Reconciliation error: ${e.message}`),
  });

  const healthRows: ChannelHealthView[] = health.data ?? [];

  return (
    <div className="min-h-screen flex flex-col">
      <header className="border-b border-slate-800 bg-slate-900/80 backdrop-blur sticky top-0 z-10">
        <div className="max-w-7xl mx-auto px-6 py-4 flex flex-wrap items-center justify-between gap-4">
          <div>
            <h1 className="text-xl font-semibold tracking-tight text-white">
              NEXUS <span className="text-cyan-400">Ops Console</span>
            </h1>
            <p className="text-xs text-slate-400">
              Hotel ARI Channel Distribution · Atomic Ledger · Event-Driven Sync
            </p>
          </div>
          <nav aria-label="Primary operational views" className="flex flex-wrap gap-1.5" role="tablist">
            {TABS.map(({ id, label, icon: Icon }) => {
              const active = tab === id;
              return (
                <button
                  key={id}
                  role="tab"
                  aria-selected={active}
                  onClick={() => setTab(id)}
                  className={`inline-flex items-center gap-2 px-3 py-1.5 rounded-lg text-sm font-medium transition ${
                    active
                      ? "bg-cyan-500/20 text-cyan-300 border border-cyan-500/40"
                      : "text-slate-300 hover:bg-slate-800 border border-transparent"
                  }`}
                >
                  <Icon className="w-4 h-4" aria-hidden="true" />
                  {label}
                </button>
              );
            })}
          </nav>
        </div>
      </header>

      <main className="max-w-7xl w-full mx-auto px-6 py-6 flex-1 space-y-6">
        {feedback && (
          <div
            role="status"
            aria-live="polite"
            className="rounded-lg border border-cyan-500/40 bg-cyan-950/60 px-4 py-2.5 text-sm text-cyan-100"
          >
            {feedback}
          </div>
        )}

        {(summary.isError || health.isError) && (
          <div
            role="alert"
            className="rounded-lg border border-amber-500/40 bg-amber-950/40 px-4 py-3 text-sm text-amber-200 flex items-center gap-2"
          >
            <AlertTriangle className="w-4 h-4 shrink-0" aria-hidden="true" />
            Backend services are unreachable on localhost (ports 8080/8081/8082). Start with{" "}
            <code className="px-1.5 py-0.5 bg-slate-900 rounded">docker compose up --build</code> to stream live data.
          </div>
        )}

        {tab === "overview" && (
          <section aria-labelledby="overview-heading" className="space-y-6">
            <h2 id="overview-heading" className="sr-only">System Overview</h2>
            <div className="grid grid-cols-2 lg:grid-cols-4 gap-4">
              <KpiCard label="Confirmed Bookings" value={summary.data?.confirmedReservations ?? "—"} accent="text-emerald-400" />
              <KpiCard label="Open Incidents" value={summary.data?.openIncidents ?? "—"} accent="text-rose-400" />
              <KpiCard label="Pending Outbox" value={summary.data?.pendingOutboxEvents ?? "—"} accent="text-amber-400" />
              <KpiCard label="Active Holds" value={summary.data?.activeHolds ?? "—"} accent="text-cyan-400" />
            </div>

            <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-5">
              <h3 className="text-sm font-medium text-slate-200 mb-4">Channel Distribution Queue Depth</h3>
              <div className="h-64 w-full">
                <ResponsiveContainer width="100%" height="100%">
                  <BarChart data={healthRows}>
                    <CartesianGrid strokeDasharray="3 3" stroke="#1e293b" />
                    <XAxis dataKey="channelCode" stroke="#94a3b8" />
                    <YAxis stroke="#94a3b8" />
                    <Tooltip contentStyle={{ backgroundColor: "#0f172a", borderColor: "#334155" }} />
                    <Bar dataKey="synced" fill="#10b981" name="Synced" />
                    <Bar dataKey="pending" fill="#38bdf8" name="Pending" />
                    <Bar dataKey="retrying" fill="#f59e0b" name="Retrying" />
                    <Bar dataKey="dead" fill="#f43f5e" name="Dead" />
                  </BarChart>
                </ResponsiveContainer>
              </div>
            </div>
          </section>
        )}

        {tab === "inventory" && (
          <section aria-labelledby="ari-heading" className="space-y-6">
            <div className="flex flex-wrap items-center justify-between gap-3">
              <h2 id="ari-heading" className="text-lg font-semibold">ARI Nightly Ledger (BLR-GRAND)</h2>
              <div className="flex flex-wrap items-center gap-2">
                <label className="inline-flex items-center gap-1.5 text-xs text-slate-400">
                  BAR (INR):
                  <input
                    type="number"
                    min={0}
                    value={rateInput}
                    aria-label="Bulk BAR rate in INR"
                    onChange={(e) => setRateInput(e.target.value)}
                    className="w-24 rounded-lg bg-slate-900 border border-slate-700 px-2 py-1 text-sm text-white"
                  />
                </label>
                <button
                  onClick={() => updateBarRate.mutate(Number(rateInput) || 0)}
                  className="px-3 py-1.5 rounded-lg bg-slate-800 hover:bg-slate-700 border border-slate-700 text-sm font-medium text-slate-100"
                >
                  Apply 7d Rate
                </button>
                <button
                  onClick={() => quickBook.mutate(isoPlusDays(1))}
                  className="px-3 py-1.5 rounded-lg bg-cyan-600 hover:bg-cyan-500 text-sm font-medium text-white"
                >
                  + Direct Book Tomorrow
                </button>
              </div>
            </div>
            <div className="overflow-x-auto rounded-xl border border-slate-800">
              <table className="w-full text-sm text-left">
                <thead className="bg-slate-900 text-slate-400">
                  <tr>
                    <th className="px-4 py-3">Room</th>
                    <th className="px-4 py-3">Stay Date</th>
                    <th className="px-4 py-3">Supply</th>
                    <th className="px-4 py-3">Direct</th>
                    <th className="px-4 py-3">OTA</th>
                    <th className="px-4 py-3">Held</th>
                    <th className="px-4 py-3">Available</th>
                    <th className="px-4 py-3">BAR Rate</th>
                    <th className="px-4 py-3">Stop Sell</th>
                    <th className="px-4 py-3">Ver</th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-slate-800">
                  {(availability.data ?? []).map((r) => (
                    <tr key={r.id} className="hover:bg-slate-900/50">
                      <td className="px-4 py-2.5 font-mono text-xs">{r.roomTypeCode}</td>
                      <td className="px-4 py-2.5">{r.stayDate}</td>
                      <td className="px-4 py-2.5">{r.totalSellable}</td>
                      <td className="px-4 py-2.5">{r.confirmedDirect}</td>
                      <td className="px-4 py-2.5">{r.confirmedChannel}</td>
                      <td className="px-4 py-2.5">{r.heldQty}</td>
                      <td className={`px-4 py-2.5 font-semibold ${r.availableQty < 0 ? "text-rose-400" : "text-emerald-400"}`}>
                        {r.availableQty}
                      </td>
                      <td className="px-4 py-2.5 font-mono text-xs text-slate-300">
                        {(() => {
                          const rate = rateByKey.get(`${r.roomTypeId}:${r.stayDate}`);
                          return rate ? `${rate.currency} ${(rate.priceMinor / 100).toFixed(0)}` : "—";
                        })()}
                      </td>
                      <td className="px-4 py-2.5">
                        <button
                          onClick={() =>
                            toggleStop.mutate({
                              roomTypeId: r.roomTypeId,
                              stayDate: r.stayDate,
                              stopSell: !r.stopSell,
                            })
                          }
                          aria-label={`Toggle stop sell for ${r.roomTypeCode} on ${r.stayDate}`}
                          className={`px-2 py-0.5 rounded text-xs font-medium transition ${
                            r.stopSell
                              ? "bg-rose-500/20 text-rose-300 hover:bg-rose-500/30"
                              : "bg-slate-800 text-slate-400 hover:bg-slate-700"
                          }`}
                        >
                          {r.stopSell ? "STOP" : "OPEN"}
                        </button>
                      </td>
                      <td className="px-4 py-2.5 font-mono text-xs text-slate-400">v{r.version}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>

            <div className="overflow-x-auto rounded-xl border border-slate-800">
              <table className="w-full text-sm text-left">
                <thead className="bg-slate-900 text-slate-400">
                  <tr>
                    <th className="px-4 py-3">Code</th>
                    <th className="px-4 py-3">Source</th>
                    <th className="px-4 py-3">Guest Ref</th>
                    <th className="px-4 py-3">Status</th>
                    <th className="px-4 py-3">Action</th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-slate-800">
                  {(reservations.data ?? []).map((res) => (
                    <tr key={res.id}>
                      <td className="px-4 py-2.5 font-mono text-xs">{res.confirmationCode}</td>
                      <td className="px-4 py-2.5">{res.source}</td>
                      <td className="px-4 py-2.5">{res.guestRef}</td>
                      <td className="px-4 py-2.5">{res.status}</td>
                      <td className="px-4 py-2.5">
                        {res.status === "CONFIRMED" && (
                          <button
                            onClick={() => cancelRes.mutate(res.id)}
                            className="text-xs px-2.5 py-1 rounded border border-rose-500/40 text-rose-300 hover:bg-rose-950/60"
                          >
                            Cancel
                          </button>
                        )}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </section>
        )}

        {tab === "sync" && (
          <section aria-labelledby="sync-heading" className="grid md:grid-cols-3 gap-4">
            <h2 id="sync-heading" className="sr-only">Channel Synchronization Health</h2>
            {healthRows.map((ch) => (
              <div key={ch.channelCode} className="rounded-xl border border-slate-800 bg-slate-900/60 p-5 space-y-4">
                <div className="flex items-center justify-between">
                  <h3 className="font-semibold text-white">{ch.channelCode}</h3>
                  <span
                    className={`px-2 py-0.5 rounded text-xs font-medium ${
                      ch.circuitState === "CLOSED"
                        ? "bg-emerald-500/20 text-emerald-300"
                        : "bg-rose-500/20 text-rose-300"
                    }`}
                  >
                    CB: {ch.circuitState}
                  </span>
                </div>
                <dl className="grid grid-cols-2 gap-2 text-sm">
                  <div><dt className="text-slate-400">Synced</dt><dd className="font-mono text-emerald-400">{ch.synced}</dd></div>
                  <div><dt className="text-slate-400">Pending</dt><dd className="font-mono text-cyan-400">{ch.pending}</dd></div>
                  <div><dt className="text-slate-400">Retrying</dt><dd className="font-mono text-amber-400">{ch.retrying}</dd></div>
                  <div><dt className="text-slate-400">Dead</dt><dd className="font-mono text-rose-400">{ch.dead}</dd></div>
                  <div className="col-span-2"><dt className="text-slate-400">Max Version Lag</dt><dd className="font-mono">{ch.maxVersionLag}</dd></div>
                </dl>
                <button
                  onClick={() => reconcile.mutate(ch.channelCode)}
                  className="w-full inline-flex items-center justify-center gap-2 px-3 py-2 rounded-lg bg-slate-800 hover:bg-slate-700 text-sm font-medium"
                >
                  <RefreshCw className="w-4 h-4" aria-hidden="true" />
                  Run Reconciliation
                </button>
              </div>
            ))}
            <div className="md:col-span-3 rounded-xl border border-slate-800 bg-slate-900/60 p-5">
              <h3 className="font-semibold text-white mb-3">Recent Reconciliation Runs</h3>
              {(reconciliations.data ?? []).length === 0 ? (
                <p className="text-sm text-slate-400">No reconciliation runs recorded yet.</p>
              ) : (
                <div className="overflow-x-auto">
                  <table className="w-full text-sm text-left">
                    <thead className="text-slate-400 border-b border-slate-800">
                      <tr>
                        <th className="py-2 pr-4">Channel</th>
                        <th className="py-2 pr-4">Status</th>
                        <th className="py-2 pr-4">Checked</th>
                        <th className="py-2 pr-4">Drift</th>
                        <th className="py-2 pr-4">Repaired</th>
                      </tr>
                    </thead>
                    <tbody className="divide-y divide-slate-800">
                      {(reconciliations.data ?? []).slice(0, 10).map((run) => (
                        <tr key={run.id}>
                          <td className="py-2 pr-4 font-mono text-xs">{run.channelCode}</td>
                          <td className="py-2 pr-4">{run.status}</td>
                          <td className="py-2 pr-4">{run.checkedCount}</td>
                          <td className="py-2 pr-4 text-amber-300">{run.driftCount}</td>
                          <td className="py-2 pr-4 text-emerald-400">{run.repairedCount}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )}
            </div>
          </section>
        )}

        {tab === "incidents" && (
          <section aria-labelledby="inc-heading" className="grid lg:grid-cols-2 gap-6">
            <h2 id="inc-heading" className="sr-only">Oversell Incidents and Dead Letter Queue</h2>
            <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-5 space-y-3">
              <h3 className="font-semibold text-white">Oversell & Conflict Incidents</h3>
              {(incidents.data ?? []).length === 0 ? (
                <p className="text-sm text-slate-400 flex items-center gap-2">
                  <CheckCircle2 className="w-4 h-4 text-emerald-400" aria-hidden="true" />
                  No incidents recorded.
                </p>
              ) : (
                <ul className="space-y-2">
                  {(incidents.data ?? []).map((inc) => (
                    <li key={inc.id} className="rounded-lg border border-slate-800 p-3 flex items-center justify-between gap-2 text-sm">
                      <div>
                        <p className="font-medium text-rose-300">{inc.incidentType} · Deficit {inc.deficitQty}</p>
                        <p className="text-xs text-slate-400">{inc.stayDate ?? "N/A"} · {inc.status}</p>
                      </div>
                      {inc.status !== "RESOLVED" && (
                        <button
                          onClick={() => resolveInc.mutate(inc.id)}
                          className="px-2.5 py-1 rounded bg-emerald-600 hover:bg-emerald-500 text-xs font-medium text-white"
                        >
                          Resolve
                        </button>
                      )}
                    </li>
                  ))}
                </ul>
              )}
            </div>

            <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-5 space-y-3">
              <h3 className="font-semibold text-white">Dead-Letter Queue (DLQ)</h3>
              {(dlq.data ?? []).length === 0 ? (
                <p className="text-sm text-slate-400">Queue empty.</p>
              ) : (
                <ul className="space-y-2">
                  {(dlq.data ?? []).map((item) => (
                    <li key={item.id} className="rounded-lg border border-slate-800 p-3 flex items-center justify-between gap-2 text-sm">
                      <div>
                        <p className="font-medium">{item.channelCode} · {item.reasonCode}</p>
                        <p className="text-xs text-slate-400">{item.errorMessage ?? "—"} ({item.status})</p>
                      </div>
                      {item.status === "OPEN" && (
                        <button
                          onClick={() => replayDlq.mutate(item.id)}
                          className="px-2.5 py-1 rounded bg-cyan-600 hover:bg-cyan-500 text-xs font-medium text-white"
                        >
                          Replay
                        </button>
                      )}
                    </li>
                  ))}
                </ul>
              )}
            </div>
            <div className="lg:col-span-2 rounded-xl border border-slate-800 bg-slate-900/60 p-5 space-y-3">
              <h3 className="font-semibold text-white">Inbound Webhook Inbox (Dedupe &amp; Tombstone Audit)</h3>
              {(inbound.data ?? []).length === 0 ? (
                <p className="text-sm text-slate-400">No inbound webhooks received yet.</p>
              ) : (
                <div className="overflow-x-auto">
                  <table className="w-full text-sm text-left">
                    <thead className="text-slate-400 border-b border-slate-800">
                      <tr>
                        <th className="py-2 pr-4">Channel</th>
                        <th className="py-2 pr-4">Ext Reservation</th>
                        <th className="py-2 pr-4">Rev</th>
                        <th className="py-2 pr-4">Type</th>
                        <th className="py-2 pr-4">Status</th>
                        <th className="py-2 pr-4">Note</th>
                      </tr>
                    </thead>
                    <tbody className="divide-y divide-slate-800">
                      {(inbound.data ?? []).slice(0, 15).map((m) => (
                        <tr key={m.id}>
                          <td className="py-2 pr-4 font-mono text-xs">{m.channelCode}</td>
                          <td className="py-2 pr-4 font-mono text-xs">{m.externalReservationId}</td>
                          <td className="py-2 pr-4 font-mono text-xs">r{m.externalRevision}</td>
                          <td className="py-2 pr-4">{m.eventType}</td>
                          <td className="py-2 pr-4">
                            <span className={`px-2 py-0.5 rounded text-xs ${
                              m.status === "PROCESSED"
                                ? "bg-emerald-500/20 text-emerald-300"
                                : m.status === "STALE_IGNORED"
                                ? "bg-amber-500/20 text-amber-300"
                                : "bg-rose-500/20 text-rose-300"
                            }`}>
                              {m.status}
                            </span>
                          </td>
                          <td className="py-2 pr-4 text-xs text-slate-400">{m.errorReason ?? "—"}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )}
            </div>
          </section>
        )}

        {tab === "chaos" && (
          <section aria-labelledby="chaos-heading" className="space-y-6">
            <h2 id="chaos-heading" className="text-lg font-semibold">Failure Injection & Webhook Scenarios</h2>
            <div className="grid md:grid-cols-3 gap-4">
              {Object.entries(faults.data ?? {}).map(([ch, fp]) => (
                <div key={ch} className="rounded-xl border border-slate-800 bg-slate-900/60 p-5 space-y-4">
                  <div className="flex items-center justify-between">
                    <h3 className="font-semibold">{ch}</h3>
                    <button
                      onClick={() => toggleFault.mutate({ ch, patch: { offline: !fp.offline } })}
                      className={`px-3 py-1 rounded text-xs font-semibold ${
                        fp.offline ? "bg-rose-600 text-white" : "bg-emerald-600 text-white"
                      }`}
                    >
                      {fp.offline ? "OFFLINE (Restore)" : "ONLINE (Kill)"}
                    </button>
                  </div>
                  <div className="text-xs text-slate-300 space-y-3">
                    <label className="block space-y-1">
                      <span className="flex justify-between text-slate-400">
                        <span>Latency Injection</span>
                        <span className="font-mono text-slate-200">{fp.latencyMs} ms</span>
                      </span>
                      <input
                        type="range"
                        min={0}
                        max={2000}
                        step={50}
                        value={fp.latencyMs}
                        aria-label={`Latency milliseconds for ${ch}`}
                        onChange={(e) => toggleFault.mutate({ ch, patch: { latencyMs: Number(e.target.value) } })}
                        className="w-full accent-cyan-500"
                      />
                    </label>
                    <label className="block space-y-1">
                      <span className="flex justify-between text-slate-400">
                        <span>Error Rate (502)</span>
                        <span className="font-mono text-slate-200">{Math.round(fp.errorRate * 100)}%</span>
                      </span>
                      <input
                        type="range"
                        min={0}
                        max={100}
                        step={5}
                        value={Math.round(fp.errorRate * 100)}
                        aria-label={`Error rate percentage for ${ch}`}
                        onChange={(e) => toggleFault.mutate({ ch, patch: { errorRate: Number(e.target.value) / 100 } })}
                        className="w-full accent-rose-500"
                      />
                    </label>
                  </div>
                  <button
                    onClick={() =>
                      nexusApi.injectDrift(ch, DEMO_ROOM_ID, isoPlusDays(1), 99)
                        .then(() => notify(`Injected drift (avail=99) into ${ch}`))
                    }
                    className="w-full py-1.5 rounded bg-amber-600/80 hover:bg-amber-500 text-xs font-medium text-white"
                  >
                    Corrupt Channel Inventory (Drift)
                  </button>
                </div>
              ))}
            </div>

            <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-5 flex flex-wrap gap-3">
              <button
                onClick={() =>
                  nexusApi.emitScenario("CHANNEL_A", "DUPLICATE")
                    .then(() => notify("Emitted duplicate CREATE webhook to CHANNEL_A"))
                }
                className="px-4 py-2 rounded-lg bg-slate-800 hover:bg-slate-700 text-sm"
              >
                Scenario B: Duplicate Webhook
              </button>
              <button
                onClick={() =>
                  nexusApi.emitScenario("CHANNEL_A", "OUT_OF_ORDER_CANCEL_FIRST")
                    .then(() => notify("Emitted CANCEL(rev=3) before CREATE(rev=1)"))
                }
                className="px-4 py-2 rounded-lg bg-slate-800 hover:bg-slate-700 text-sm"
              >
                Scenario C: Cancel Before Create
              </button>
              <button
                onClick={() =>
                  nexusApi.emitScenario("CHANNEL_B", "CREATE", 15)
                    .then(() => notify("Emitted force-accepted OTA booking qty=15 (triggers OVERSELL + STOP_SELL)"))
                }
                className="px-4 py-2 rounded-lg bg-rose-700 hover:bg-rose-600 text-sm font-medium text-white"
              >
                Force Oversell (qty=15)
              </button>
            </div>
          </section>
        )}
      </main>
    </div>
  );
}

function KpiCard({ label, value, accent }: { label: string; value: number | string; accent: string }) {
  return (
    <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-5">
      <p className="text-xs uppercase tracking-wider text-slate-400">{label}</p>
      <p className={`mt-2 text-3xl font-bold font-mono ${accent}`}>{value}</p>
    </div>
  );
}
