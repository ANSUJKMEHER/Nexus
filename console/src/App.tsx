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
  Legend,
  ResponsiveContainer,
  Tooltip,
  XAxis,
  YAxis,
} from "recharts";
import { nexusApi, type ChannelHealthView } from "./api";
import { createInitialDemoState, type DemoState } from "./demoData";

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
  const [demoMode, setDemoMode] = useState<boolean>(
    () => new URLSearchParams(window.location.search).get("demo") === "1",
  );
  const [demo, setDemo] = useState<DemoState>(() => createInitialDemoState());
  const qc = useQueryClient();

  const summary = useQuery({ queryKey: ["summary"], queryFn: nexusApi.getCoreSummary, enabled: !demoMode });
  const health = useQuery({ queryKey: ["health"], queryFn: nexusApi.getChannelHealth, enabled: !demoMode });
  const availability = useQuery({
    queryKey: ["availability"],
    queryFn: () => nexusApi.getAvailability(DEMO_PROPERTY_ID, isoPlusDays(0), isoPlusDays(6)),
    enabled: !demoMode,
  });
  const rates = useQuery({
    queryKey: ["rates"],
    queryFn: () => nexusApi.getRates(DEMO_PROPERTY_ID, isoPlusDays(0), isoPlusDays(6)),
    enabled: !demoMode,
  });
  const reservations = useQuery({ queryKey: ["reservations"], queryFn: nexusApi.getReservations, enabled: !demoMode });
  const incidents = useQuery({ queryKey: ["incidents"], queryFn: nexusApi.getIncidents, enabled: !demoMode });
  const inbound = useQuery({ queryKey: ["inbound"], queryFn: nexusApi.getInboundMessages, enabled: !demoMode });
  const dlq = useQuery({ queryKey: ["dlq"], queryFn: nexusApi.getDeadLetters, enabled: !demoMode });
  const reconciliations = useQuery({ queryKey: ["reconciliations"], queryFn: nexusApi.getReconciliations, enabled: !demoMode });
  const faults = useQuery({ queryKey: ["faults"], queryFn: nexusApi.getFaults, enabled: !demoMode });

  const viewSummary = demoMode ? demo.summary : summary.data;
  const viewHealth: ChannelHealthView[] = demoMode ? demo.health : (health.data ?? []);
  const viewInventory = demoMode ? demo.inventory : (availability.data ?? []);
  const viewRates = demoMode ? demo.rates : (rates.data ?? []);
  const viewReservations = demoMode ? demo.reservations : (reservations.data ?? []);
  const viewIncidents = demoMode ? demo.incidents : (incidents.data ?? []);
  const viewInbound = demoMode ? demo.inbound : (inbound.data ?? []);
  const viewDlq = demoMode ? demo.dlq : (dlq.data ?? []);
  const viewReconciliations = demoMode ? demo.reconciliations : (reconciliations.data ?? []);
  const viewFaults = demoMode ? demo.faults : (faults.data ?? {});

  const rateByKey = new Map(
    viewRates.map((rt) => [`${rt.roomTypeId}:${rt.stayDate}`, rt]),
  );

  const notify = (msg: string) => {
    setFeedback(msg);
    setTimeout(() => setFeedback(null), 5000);
  };

  const updateBarRate = useMutation({
    mutationFn: async (majorPrice: number) => {
      if (demoMode) {
        setDemo((prev) => ({
          ...prev,
          rates: prev.rates.map((rt) =>
            rt.roomTypeId === DEMO_ROOM_ID ? { ...rt, priceMinor: Math.round(majorPrice * 100) } : rt,
          ),
        }));
        return;
      }
      return nexusApi.updateRates(DEMO_ROOM_ID, DEMO_RATE_PLAN_ID, isoPlusDays(0), isoPlusDays(6), Math.round(majorPrice * 100), "INR");
    },
    onSuccess: () => {
      notify(`Updated 7-day BAR rate to INR ${rateInput}${demoMode ? " (Demo Preview)" : " and emitted rate.changed.v1 outbox events"}`);
      if (!demoMode) qc.invalidateQueries({ queryKey: ["rates"] });
    },
    onError: (e: Error) => notify(`Rate update failed: ${e.message}`),
  });

  const toggleStop = useMutation({
    mutationFn: async ({ roomTypeId, stayDate, stopSell }: { roomTypeId: string; stayDate: string; stopSell: boolean }) => {
      if (demoMode) {
        setDemo((prev) => ({
          ...prev,
          inventory: prev.inventory.map((r) =>
            r.roomTypeId === roomTypeId && r.stayDate === stayDate ? { ...r, stopSell, version: r.version + 1 } : r,
          ),
        }));
        return;
      }
      return nexusApi.toggleStopSell(roomTypeId, stayDate, stopSell);
    },
    onSuccess: (_, v) => {
      notify(`${v.stopSell ? "Enabled" : "Cleared"} STOP_SELL for ${v.stayDate}`);
      if (!demoMode) qc.invalidateQueries({ queryKey: ["availability"] });
    },
  });

  const quickBook = useMutation({
    mutationFn: async (stayDate: string) => {
      if (demoMode) {
        setDemo((prev) => ({
          ...prev,
          summary: { ...prev.summary, confirmedReservations: prev.summary.confirmedReservations + 1 },
          inventory: prev.inventory.map((r) =>
            r.roomTypeId === DEMO_ROOM_ID && r.stayDate === stayDate && r.availableQty > 0
              ? { ...r, confirmedDirect: r.confirmedDirect + 1, availableQty: r.availableQty - 1, version: r.version + 1 }
              : r,
          ),
          reservations: [
            {
              id: `demo-res-${Date.now()}`,
              confirmationCode: `NX-${Math.random().toString(36).slice(2, 10).toUpperCase()}`,
              source: "DIRECT",
              guestRef: "DEMO-CONSOLE-GUEST",
              status: "CONFIRMED",
              version: 1,
              totalMinor: 850000,
              currency: "INR",
              createdAt: new Date().toISOString(),
            },
            ...prev.reservations,
          ],
        }));
        return { confirmationCode: "DEMO-BOOKED" };
      }
      return nexusApi.createQuickBooking(DEMO_PROPERTY_ID, DEMO_ROOM_ID, stayDate);
    },
    onSuccess: (res) => {
      notify(`Confirmed direct booking ${res.confirmationCode}`);
      if (!demoMode) {
        qc.invalidateQueries({ queryKey: ["availability"] });
        qc.invalidateQueries({ queryKey: ["reservations"] });
        qc.invalidateQueries({ queryKey: ["summary"] });
      }
    },
    onError: (e: Error) => notify(`Booking rejected: ${e.message}`),
  });

  const cancelRes = useMutation({
    mutationFn: async (id: string) => {
      if (demoMode) {
        setDemo((prev) => ({
          ...prev,
          reservations: prev.reservations.map((r) => (r.id === id ? { ...r, status: "CANCELLED" } : r)),
        }));
        return { confirmationCode: id };
      }
      return nexusApi.cancelReservation(id);
    },
    onSuccess: (res) => {
      notify(`Cancelled ${res.confirmationCode}`);
      if (!demoMode) qc.invalidateQueries();
    },
  });

  const resolveInc = useMutation({
    mutationFn: async (id: string) => {
      if (demoMode) {
        setDemo((prev) => ({
          ...prev,
          summary: { ...prev.summary, openIncidents: Math.max(0, prev.summary.openIncidents - 1) },
          incidents: prev.incidents.map((i) => (i.id === id ? { ...i, status: "RESOLVED" } : i)),
        }));
        return;
      }
      return nexusApi.resolveIncident(id, "ROOM_UPGRADED", "Resolved via Ops Console");
    },
    onSuccess: () => {
      notify("Incident marked RESOLVED");
      if (!demoMode) {
        qc.invalidateQueries({ queryKey: ["incidents"] });
        qc.invalidateQueries({ queryKey: ["summary"] });
      }
    },
  });

  const replayDlq = useMutation({
    mutationFn: async (id: string) => {
      if (demoMode) {
        setDemo((prev) => ({
          ...prev,
          dlq: prev.dlq.map((d) => (d.id === id ? { ...d, status: "REPLAYED" } : d)),
        }));
        return;
      }
      return nexusApi.replayDeadLetter(id);
    },
    onSuccess: () => {
      notify("Dead-letter item re-queued for dispatch");
      if (!demoMode) {
        qc.invalidateQueries({ queryKey: ["dlq"] });
        qc.invalidateQueries({ queryKey: ["health"] });
      }
    },
  });

  const toggleFault = useMutation({
    mutationFn: async ({ ch, patch }: { ch: string; patch: { offline?: boolean; latencyMs?: number; errorRate?: number } }) => {
      if (demoMode) {
        setDemo((prev) => ({
          ...prev,
          faults: { ...prev.faults, [ch]: { ...prev.faults[ch], ...patch } },
          health: prev.health.map((h) =>
            h.channelCode === ch && patch.offline !== undefined
              ? { ...h, circuitState: patch.offline ? "OPEN" : "CLOSED" }
              : h,
          ),
        }));
        return;
      }
      return nexusApi.updateFaults(ch, patch);
    },
    onSuccess: (_, vars) => {
      notify(`Updated fault profile for ${vars.ch}`);
      if (!demoMode) qc.invalidateQueries({ queryKey: ["faults"] });
    },
  });

  const reconcile = useMutation({
    mutationFn: async (ch: string) => {
      if (demoMode) {
        setDemo((prev) => ({
          ...prev,
          reconciliations: [
            {
              id: `demo-rec-${Date.now()}`,
              channelCode: ch,
              status: "COMPLETED",
              checkedCount: 45,
              driftCount: 3,
              repairedCount: 3,
              errorMessage: null,
              startedAt: new Date().toISOString(),
              finishedAt: new Date().toISOString(),
            },
            ...prev.reconciliations,
          ],
        }));
        return;
      }
      return nexusApi.triggerReconciliation(ch);
    },
    onSuccess: (_, ch) => {
      notify(`Reconciliation completed for ${ch}`);
      if (!demoMode) qc.invalidateQueries({ queryKey: ["health"] });
    },
    onError: (e: Error) => notify(`Reconciliation error: ${e.message}`),
  });

  const healthRows = viewHealth;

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

        {demoMode && (
          <div
            role="status"
            className="rounded-lg border border-cyan-500/30 bg-cyan-950/40 px-4 py-2.5 text-xs text-cyan-200 flex flex-wrap items-center justify-between gap-2"
          >
            <span>
              <strong>DEMO PREVIEW MODE</strong> — Displaying interactive simulated ARI state because local Docker backend is offline.
            </span>
            <button
              onClick={() => setDemoMode(false)}
              className="px-2.5 py-1 rounded border border-cyan-500/40 hover:bg-cyan-900/50 font-medium"
            >
              Switch to Live Backend
            </button>
          </div>
        )}

        {!demoMode && (summary.isError || health.isError) && (
          <div
            role="alert"
            className="rounded-lg border border-amber-500/40 bg-amber-950/40 px-4 py-3 text-sm text-amber-200 flex flex-wrap items-center justify-between gap-3"
          >
            <span className="flex items-center gap-2">
              <AlertTriangle className="w-4 h-4 shrink-0" aria-hidden="true" />
              Backend services unreachable on localhost (8080/8081/8082). Start with{" "}
              <code className="px-1.5 py-0.5 bg-slate-900 rounded">docker compose up --build</code>.
            </span>
            <button
              onClick={() => setDemoMode(true)}
              className="px-3 py-1 rounded-lg bg-amber-600 hover:bg-amber-500 text-xs font-semibold text-white"
            >
              Launch Interactive Demo Preview
            </button>
          </div>
        )}

        {tab === "overview" && (
          <section aria-labelledby="overview-heading" className="space-y-6">
            <h2 id="overview-heading" className="sr-only">System Overview</h2>
            <div className="grid grid-cols-2 lg:grid-cols-4 gap-4">
              <KpiCard label="Confirmed Bookings" value={viewSummary?.confirmedReservations ?? "—"} accent="text-emerald-400" />
              <KpiCard label="Open Incidents" value={viewSummary?.openIncidents ?? "—"} accent="text-rose-400" />
              <KpiCard label="Pending Outbox" value={viewSummary?.pendingOutboxEvents ?? "—"} accent="text-amber-400" />
              <KpiCard label="Active Holds" value={viewSummary?.activeHolds ?? "—"} accent="text-cyan-400" />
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
                    <Legend wrapperStyle={{ fontSize: "12px", color: "#cbd5e1" }} />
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
                  {viewInventory.map((r) => (
                    <tr key={r.id} className="hover:bg-slate-900/50">
                      <td className="px-4 py-2.5 font-mono text-xs">{r.roomTypeCode}</td>
                      <td className="px-4 py-2.5">{r.stayDate}</td>
                      <td className="px-4 py-2.5">{r.totalSellable}</td>
                      <td className="px-4 py-2.5">{r.confirmedDirect}</td>
                      <td className="px-4 py-2.5">{r.confirmedChannel}</td>
                      <td className="px-4 py-2.5">{r.heldQty}</td>
                      <td className={`px-4 py-2.5 font-semibold ${
                        r.availableQty < 0 ? "text-rose-400" : r.availableQty === 0 ? "text-amber-400" : "text-emerald-400"
                      }`}>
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
                  {viewReservations.map((res) => (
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
              {viewReconciliations.length === 0 ? (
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
                      {viewReconciliations.slice(0, 10).map((run) => (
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
              {viewIncidents.length === 0 ? (
                <p className="text-sm text-slate-400 flex items-center gap-2">
                  <CheckCircle2 className="w-4 h-4 text-emerald-400" aria-hidden="true" />
                  No incidents recorded.
                </p>
              ) : (
                <ul className="space-y-2">
                  {viewIncidents.map((inc) => (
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
              {viewDlq.length === 0 ? (
                <p className="text-sm text-slate-400">Queue empty.</p>
              ) : (
                <ul className="space-y-2">
                  {viewDlq.map((item) => (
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
              {viewInbound.length === 0 ? (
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
                      {viewInbound.slice(0, 15).map((m) => (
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
              {Object.entries(viewFaults).map(([ch, fp]) => (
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
                        step={5}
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
                    onClick={() => {
                      if (demoMode) {
                        setDemo((prev) => ({
                          ...prev,
                          health: prev.health.map((h) =>
                            h.channelCode === ch ? { ...h, pending: h.pending + 1, maxVersionLag: h.maxVersionLag + 1 } : h,
                          ),
                        }));
                        notify(`Injected drift (avail=99) into ${ch} (Demo Preview)`);
                        return;
                      }
                      nexusApi.injectDrift(ch, DEMO_ROOM_ID, isoPlusDays(1), 99)
                        .then(() => notify(`Injected drift (avail=99) into ${ch}`));
                    }}
                    className="w-full py-1.5 rounded bg-amber-600/80 hover:bg-amber-500 text-xs font-medium text-white"
                  >
                    Corrupt Channel Inventory (Drift)
                  </button>
                </div>
              ))}
            </div>

            <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-5 flex flex-wrap gap-3">
              <button
                onClick={() => {
                  if (demoMode) {
                    setDemo((prev) => ({
                      ...prev,
                      inbound: [
                        {
                          id: `demo-dup-${Date.now()}`,
                          channelCode: "CHANNEL_A",
                          externalEventId: `EVT-DUP-${Math.floor(Math.random() * 9000)}`,
                          externalReservationId: "OTA-DUP-DEMO",
                          externalRevision: 1,
                          eventType: "CREATE",
                          status: "STALE_IGNORED",
                          errorReason: "Duplicate externalEventId ignored",
                          receivedAt: new Date().toISOString(),
                        },
                        ...prev.inbound,
                      ],
                    }));
                    notify("Emitted duplicate CREATE webhook (Demo Preview — 1 logical booking)");
                    return;
                  }
                  nexusApi.emitScenario("CHANNEL_A", "DUPLICATE")
                    .then(() => notify("Emitted duplicate CREATE webhook to CHANNEL_A"));
                }}
                className="px-4 py-2 rounded-lg bg-slate-800 hover:bg-slate-700 text-sm"
              >
                Scenario B: Duplicate Webhook
              </button>
              <button
                onClick={() => {
                  if (demoMode) {
                    setDemo((prev) => ({
                      ...prev,
                      inbound: [
                        {
                          id: `demo-ooo-${Date.now()}`,
                          channelCode: "CHANNEL_A",
                          externalEventId: `EVT-LATE-${Math.floor(Math.random() * 9000)}`,
                          externalReservationId: "OTA-TOMB-DEMO",
                          externalRevision: 1,
                          eventType: "CREATE",
                          status: "STALE_IGNORED",
                          errorReason: "Blocked by CANCEL(rev=3) tombstone",
                          receivedAt: new Date().toISOString(),
                        },
                        ...prev.inbound,
                      ],
                    }));
                    notify("Emitted CANCEL(rev=3) before CREATE(rev=1) (Demo Preview — zombie prevented)");
                    return;
                  }
                  nexusApi.emitScenario("CHANNEL_A", "OUT_OF_ORDER_CANCEL_FIRST")
                    .then(() => notify("Emitted CANCEL(rev=3) before CREATE(rev=1)"));
                }}
                className="px-4 py-2 rounded-lg bg-slate-800 hover:bg-slate-700 text-sm"
              >
                Scenario C: Cancel Before Create
              </button>
              <button
                onClick={() => {
                  if (demoMode) {
                    setDemo((prev) => ({
                      ...prev,
                      summary: { ...prev.summary, openIncidents: prev.summary.openIncidents + 1 },
                      inventory: prev.inventory.map((r) =>
                        r.roomTypeId === DEMO_ROOM_ID && r.stayDate === isoPlusDays(1)
                          ? { ...r, confirmedChannel: r.confirmedChannel + 15, availableQty: r.availableQty - 15, stopSell: true, version: r.version + 1 }
                          : r,
                      ),
                      incidents: [
                        {
                          id: `demo-inc-${Date.now()}`,
                          reservationId: null,
                          roomTypeId: DEMO_ROOM_ID,
                          stayDate: isoPlusDays(1),
                          incidentType: "OVERSELL",
                          deficitQty: 14,
                          status: "OPEN",
                          resolutionType: null,
                          resolutionNote: null,
                          createdAt: new Date().toISOString(),
                        },
                        ...prev.incidents,
                      ],
                    }));
                    notify("Force-accepted OTA booking qty=15 — OPEN OVERSELL incident + STOP_SELL enabled!");
                    return;
                  }
                  nexusApi.emitScenario("CHANNEL_B", "CREATE", 15)
                    .then(() => notify("Emitted force-accepted OTA booking qty=15 (triggers OVERSELL + STOP_SELL)"));
                }}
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
