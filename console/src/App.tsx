import { useMemo, useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Activity,
  AlertTriangle,
  Building2,
  CalendarDays,
  CheckCircle2,
  Clock3,
  Flame,
  RefreshCw,
  Search,
  Send,
  Server,
  ShieldAlert,
  Sparkles,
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
import { PipelineFlow } from "./components/PipelineFlow";
import { EventFeed, type ActivityEntry } from "./components/EventFeed";

type TabId = "overview" | "inventory" | "sync" | "incidents" | "chaos";

const TABS: { id: TabId; label: string; shortLabel: string; icon: typeof Activity }[] = [
  { id: "overview", label: "Overview", shortLabel: "Overview", icon: Activity },
  { id: "inventory", label: "ARI & Bookings", shortLabel: "ARI", icon: CalendarDays },
  { id: "sync", label: "Channel Sync", shortLabel: "Sync", icon: Server },
  { id: "incidents", label: "Incidents & DLQ", shortLabel: "Incidents", icon: ShieldAlert },
  { id: "chaos", label: "Chaos Controls", shortLabel: "Chaos", icon: Flame },
];

const DEMO_PROPERTY_ID = "11111111-1111-1111-1111-111111111111";
const DEMO_ROOM_ID = "aaaaaaaa-0000-0000-0000-000000000001";
const DEMO_RATE_PLAN_ID = "bbbbbbbb-0000-0000-0000-000000000001";

const CHANNEL_META: Record<string, { name: string; trait: string }> = {
  CHANNEL_A: { name: "AeroStay", trait: "Modern REST · Version-Fenced · 20/s" },
  CHANNEL_B: { name: "LegacyTrips", trait: "Legacy snake_case · Blind · 5/s" },
  CHANNEL_C: { name: "FlashBeds", trait: "Flaky High-Latency · Retry-Tested" },
};

function isoPlusDays(days: number): string {
  const d = new Date();
  d.setDate(d.getDate() + days);
  return d.toISOString().slice(0, 10);
}

function nowTime(): string {
  return new Date().toLocaleTimeString("en-GB", { hour12: false });
}

function initialFeed(): ActivityEntry[] {
  return [
    { id: "f1", ts: nowTime(), level: "warn", source: "RECON", message: "Channel B drift repaired: checked 45 rows, repaired 42 mismatches (288 ms)." },
    { id: "f2", ts: nowTime(), level: "info", source: "INBOX", message: "Late CREATE(rev=1) for OTA-7F3A19BC ignored — CANCEL(rev=3) tombstone active." },
    { id: "f3", ts: nowTime(), level: "error", source: "OVERSELL", message: "Force-accepted CHANNEL_B booking on EXEC-STE; STOP_SELL enabled automatically." },
    { id: "f4", ts: nowTime(), level: "success", source: "CORE", message: "Concurrency check passed: 50 threads vs 10 rooms -> 10 booked, 40 returned 409." },
  ];
}

export default function App() {
  const [tab, setTab] = useState<TabId>("overview");
  const [toast, setToast] = useState<{ msg: string; level: ActivityEntry["level"] } | null>(null);
  const [rateInput, setRateInput] = useState<string>("9500");
  const [roomFilter, setRoomFilter] = useState<string>("ALL");
  const [inboundFilter, setInboundFilter] = useState<string>("");
  const [demoMode, setDemoMode] = useState<boolean>(
    () => new URLSearchParams(window.location.search).get("demo") === "1",
  );
  const [demo, setDemo] = useState<DemoState>(() => createInitialDemoState());
  const [feed, setFeed] = useState<ActivityEntry[]>(() => initialFeed());
  const qc = useQueryClient();

  const pushLog = (source: string, message: string, level: ActivityEntry["level"] = "info") => {
    setFeed((prev) => [{ id: `${Date.now()}-${Math.random()}`, ts: nowTime(), level, source, message }, ...prev].slice(0, 30));
    setToast({ msg: message, level });
    setTimeout(() => setToast(null), 4500);
  };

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

  const rateByKey = useMemo(
    () => new Map(viewRates.map((rt) => [`${rt.roomTypeId}:${rt.stayDate}`, rt])),
    [viewRates],
  );

  const filteredInventory = useMemo(
    () => (roomFilter === "ALL" ? viewInventory : viewInventory.filter((r) => r.roomTypeCode === roomFilter)),
    [viewInventory, roomFilter],
  );

  const filteredInbound = useMemo(() => {
    const q = inboundFilter.trim().toLowerCase();
    if (!q) return viewInbound;
    return viewInbound.filter(
      (m) =>
        m.channelCode.toLowerCase().includes(q) ||
        m.externalReservationId.toLowerCase().includes(q) ||
        m.status.toLowerCase().includes(q) ||
        m.eventType.toLowerCase().includes(q),
    );
  }, [viewInbound, inboundFilter]);

  const uniqueDates = useMemo(
    () => Array.from(new Set(viewInventory.map((r) => r.stayDate))).sort(),
    [viewInventory],
  );
  const uniqueRooms = useMemo(
    () => Array.from(new Set(viewInventory.map((r) => r.roomTypeCode))).sort(),
    [viewInventory],
  );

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
      pushLog("RATE", `Updated 7-day DLX-KING BAR rate to INR ${rateInput} (rate.changed.v1)`, "success");
      if (!demoMode) qc.invalidateQueries({ queryKey: ["rates"] });
    },
    onError: (e: Error) => pushLog("RATE", `Rate update failed: ${e.message}`, "error"),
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
      pushLog("ARI", `${v.stopSell ? "Enabled" : "Cleared"} STOP_SELL for ${v.stayDate}`, v.stopSell ? "warn" : "success");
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
      pushLog("BOOK", `Confirmed direct reservation ${res.confirmationCode} (inventory.changed.v1)`, "success");
      if (!demoMode) {
        qc.invalidateQueries({ queryKey: ["availability"] });
        qc.invalidateQueries({ queryKey: ["reservations"] });
        qc.invalidateQueries({ queryKey: ["summary"] });
      }
    },
    onError: (e: Error) => pushLog("BOOK", `Rejected: ${e.message}`, "warn"),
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
      pushLog("BOOK", `Cancelled ${res.confirmationCode}; inventory released`, "info");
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
      pushLog("INCIDENT", "Oversell incident marked RESOLVED (ROOM_UPGRADED)", "success");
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
      pushLog("DLQ", "Re-queued dead-letter item for audited replay dispatch", "info");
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
      const desc = vars.patch.offline !== undefined
        ? `${vars.ch} toggled ${vars.patch.offline ? "OFFLINE (CB OPEN)" : "ONLINE (CB CLOSED)"}`
        : `${vars.ch} fault profile updated`;
      pushLog("CHAOS", desc, vars.patch.offline ? "error" : "info");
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
      pushLog("RECON", `Reconciliation completed for ${ch} — drift repaired`, "success");
      if (!demoMode) qc.invalidateQueries({ queryKey: ["health"] });
    },
    onError: (e: Error) => pushLog("RECON", `Reconciliation error: ${e.message}`, "error"),
  });

  return (
    <div className="min-h-screen ops-backdrop flex flex-col bg-slate-950 text-slate-100">
      {/* Sticky Top Control Bar */}
      <header className="sticky top-0 z-30 border-b border-slate-800/90 bg-slate-950/85 backdrop-blur-xl">
        <div className="max-w-7xl mx-auto px-4 sm:px-6">
          <div className="h-16 flex items-center justify-between gap-4">
            <div className="flex items-center gap-3 min-w-0">
              <div className="h-9 w-9 rounded-xl bg-gradient-to-br from-cyan-400 to-blue-600 flex items-center justify-center shadow-lg shadow-cyan-500/20 shrink-0">
                <Activity className="h-5 w-5 text-slate-950 stroke-[2.5]" aria-hidden="true" />
              </div>
              <div className="min-w-0">
                <div className="flex items-center gap-2">
                  <h1 className="text-base sm:text-lg font-bold tracking-tight text-white truncate">
                    Nexus
                  </h1>
                  <span className="hidden sm:inline-flex items-center rounded-md border border-slate-700/80 bg-slate-900 px-1.5 py-0.5 text-[10px] font-mono text-slate-300">
                    ARI ENGINE
                  </span>
                </div>
                <p className="text-[11px] text-slate-400 hidden sm:block truncate">
                  Hotel Channel Distribution &amp; Reservation Control Tower
                </p>
              </div>
            </div>

            <div className="flex items-center gap-2.5 shrink-0">
              <div className="hidden md:flex items-center gap-1.5 rounded-lg border border-slate-800 bg-slate-900/90 px-2.5 py-1.5 text-xs text-slate-300">
                <Building2 className="h-3.5 w-3.5 text-cyan-400" aria-hidden="true" />
                <span className="font-mono text-[11px]">BLR-GRAND</span>
                <span className="text-slate-500">·</span>
                <span className="text-slate-400 text-[11px]">INR</span>
              </div>

              <button
                onClick={() => setDemoMode((m) => !m)}
                className={`inline-flex items-center gap-1.5 rounded-lg border px-2.5 py-1.5 text-xs font-medium transition ${
                  demoMode
                    ? "border-cyan-500/40 bg-cyan-500/10 text-cyan-300 hover:bg-cyan-500/20"
                    : "border-emerald-500/40 bg-emerald-500/10 text-emerald-300 hover:bg-emerald-500/20"
                }`}
              >
                <span className={`h-1.5 w-1.5 rounded-full ${demoMode ? "bg-cyan-400" : "bg-emerald-400 animate-pulse-slow"}`} />
                {demoMode ? "Demo Mode" : "Live API"}
              </button>
            </div>
          </div>

          {/* Dedicated single-row scrollable tab bar (never wraps awkwardly at 650px!) */}
          <nav
            aria-label="Primary operational views"
            role="tablist"
            className="flex items-center gap-1 overflow-x-auto no-scrollbar -mb-px"
          >
            {TABS.map(({ id, label, shortLabel, icon: Icon }) => {
              const active = tab === id;
              const badge =
                id === "incidents" && (viewSummary?.openIncidents ?? 0) > 0
                  ? viewSummary!.openIncidents
                  : id === "sync"
                  ? viewHealth.filter((h) => h.circuitState === "OPEN").length
                  : 0;
              return (
                <button
                  key={id}
                  role="tab"
                  aria-selected={active}
                  onClick={() => setTab(id)}
                  className={`relative shrink-0 inline-flex items-center gap-2 px-3.5 py-2.5 text-xs sm:text-sm font-medium border-b-2 transition whitespace-nowrap ${
                    active
                      ? "border-cyan-400 text-white"
                      : "border-transparent text-slate-400 hover:text-slate-200 hover:border-slate-700"
                  }`}
                >
                  <Icon className={`w-4 h-4 ${active ? "text-cyan-400" : "opacity-70"}`} aria-hidden="true" />
                  <span className="hidden sm:inline">{label}</span>
                  <span className="sm:hidden">{shortLabel}</span>
                  {badge > 0 && (
                    <span className="ml-0.5 inline-flex h-4 min-w-[16px] items-center justify-center rounded-full bg-rose-500/20 px-1 font-mono text-[10px] font-semibold text-rose-300 border border-rose-500/30">
                      {badge}
                    </span>
                  )}
                </button>
              );
            })}
          </nav>
        </div>
      </header>

      <main className="max-w-7xl w-full mx-auto px-4 sm:px-6 py-6 flex-1 space-y-6">
        {demoMode && (
          <div
            role="status"
            className="rounded-xl border border-cyan-500/25 bg-cyan-950/30 px-4 py-2.5 text-xs text-cyan-200 flex flex-wrap items-center justify-between gap-2"
          >
            <span className="inline-flex items-center gap-2">
              <Sparkles className="h-3.5 w-3.5 text-cyan-400 shrink-0" aria-hidden="true" />
              <span>
                <strong className="font-semibold text-cyan-100">Interactive Demo Preview</strong> — Safe local simulation. Start{" "}
                <code className="font-mono bg-slate-900/80 px-1.5 py-0.5 rounded">docker compose up --build</code> for live PostgreSQL + Kafka data.
              </span>
            </span>
            <button
              onClick={() => setDemoMode(false)}
              className="text-xs font-medium text-cyan-300 hover:text-white underline underline-offset-2"
            >
              Connect Live Backend
            </button>
          </div>
        )}

        {!demoMode && (summary.isError || health.isError) && (
          <div
            role="alert"
            className="rounded-xl border border-amber-500/40 bg-amber-950/40 px-4 py-3 text-sm text-amber-200 flex flex-wrap items-center justify-between gap-3"
          >
            <span className="flex items-center gap-2">
              <AlertTriangle className="w-4 h-4 shrink-0" aria-hidden="true" />
              Local Docker backend is offline (ports 8080/8081/8082).
            </span>
            <button
              onClick={() => setDemoMode(true)}
              className="px-3 py-1.5 rounded-lg bg-amber-600 hover:bg-amber-500 text-xs font-semibold text-white transition"
            >
              Open Interactive Demo Preview
            </button>
          </div>
        )}

        {/* TAB 1: OVERVIEW */}
        {tab === "overview" && (
          <section aria-labelledby="overview-heading" className="space-y-6">
            <h2 id="overview-heading" className="sr-only">System Overview</h2>
            <div className="grid grid-cols-2 lg:grid-cols-4 gap-3 sm:gap-4">
              <KpiCard
                icon={CheckCircle2}
                label="Confirmed Bookings"
                hint="Direct + force-accepted OTA"
                value={viewSummary?.confirmedReservations ?? "—"}
                tone="emerald"
              />
              <KpiCard
                icon={ShieldAlert}
                label="Open Incidents"
                hint="Oversells & payload conflicts"
                value={viewSummary?.openIncidents ?? "—"}
                tone={(viewSummary?.openIncidents ?? 0) > 0 ? "rose" : "emerald"}
              />
              <KpiCard
                icon={Send}
                label="Pending Outbox"
                hint="Awaiting Kafka broker ACK"
                value={viewSummary?.pendingOutboxEvents ?? "—"}
                tone="amber"
              />
              <KpiCard
                icon={Clock3}
                label="Active Holds"
                hint="Expiring via SKIP LOCKED reaper"
                value={viewSummary?.activeHolds ?? "—"}
                tone="cyan"
              />
            </div>

            <PipelineFlow
              health={viewHealth}
              pendingOutbox={viewSummary?.pendingOutboxEvents ?? 0}
              openIncidents={viewSummary?.openIncidents ?? 0}
            />

            <div className="grid grid-cols-1 lg:grid-cols-2 gap-4">
              <div className="rounded-2xl border border-slate-800/80 bg-slate-900/70 backdrop-blur p-5 min-w-0">
                <div className="mb-4">
                  <h3 className="text-sm font-semibold text-white">Channel Distribution Queue Depth</h3>
                  <p className="text-xs text-slate-400">Coalesced rows per partner state machine</p>
                </div>
                <div className="h-64 w-full min-w-0">
                  <ResponsiveContainer width="100%" height="100%">
                    <BarChart data={viewHealth} barGap={4}>
                      <CartesianGrid strokeDasharray="3 3" stroke="#1e293b" vertical={false} />
                      <XAxis dataKey="channelCode" stroke="#94a3b8" fontSize={12} tickLine={false} axisLine={false} />
                      <YAxis stroke="#94a3b8" fontSize={12} tickLine={false} axisLine={false} />
                      <Tooltip
                        cursor={{ fill: "rgba(30,41,59,0.5)" }}
                        contentStyle={{
                          backgroundColor: "#0f172a",
                          borderColor: "#334155",
                          borderRadius: "10px",
                          fontSize: "12px",
                        }}
                      />
                      <Legend wrapperStyle={{ fontSize: "12px", paddingTop: "8px" }} />
                      <Bar dataKey="synced" fill="#10b981" name="Synced" radius={[4, 4, 0, 0]} />
                      <Bar dataKey="pending" fill="#38bdf8" name="Pending" radius={[4, 4, 0, 0]} />
                      <Bar dataKey="retrying" fill="#f59e0b" name="Retrying" radius={[4, 4, 0, 0]} />
                      <Bar dataKey="dead" fill="#f43f5e" name="Dead" radius={[4, 4, 0, 0]} />
                    </BarChart>
                  </ResponsiveContainer>
                </div>
              </div>

              <EventFeed entries={feed} />
            </div>
          </section>
        )}

        {/* TAB 2: ARI & BOOKINGS */}
        {tab === "inventory" && (
          <section aria-labelledby="ari-heading" className="space-y-6">
            <div className="flex flex-col lg:flex-row lg:items-center justify-between gap-4">
              <div>
                <h2 id="ari-heading" className="text-lg font-semibold text-white">
                  ARI Nightly Ledger <span className="text-slate-500 font-mono text-sm">BLR-GRAND</span>
                </h2>
                <p className="text-xs text-slate-400">
                  Availability, minor-unit BAR rates, <code className="font-mono">min_los</code> restrictions, and <code className="font-mono">STOP_SELL</code> controls
                </p>
              </div>
              <div className="flex flex-wrap items-center gap-2">
                <label className="inline-flex items-center gap-1.5 text-xs text-slate-400 bg-slate-900 border border-slate-800 rounded-xl px-2.5 py-1">
                  <span>BAR (INR)</span>
                  <input
                    type="number"
                    min={0}
                    value={rateInput}
                    aria-label="Bulk BAR rate in INR"
                    onChange={(e) => setRateInput(e.target.value)}
                    className="w-20 bg-transparent font-mono text-sm text-white focus:outline-none tabular-nums"
                  />
                </label>
                <button
                  onClick={() => updateBarRate.mutate(Number(rateInput) || 0)}
                  className="px-3 py-1.5 rounded-xl bg-slate-800 hover:bg-slate-700 border border-slate-700 text-xs sm:text-sm font-medium text-slate-100 transition"
                >
                  Apply 7d Rate
                </button>
                <button
                  onClick={() => quickBook.mutate(isoPlusDays(1))}
                  className="px-3.5 py-1.5 rounded-xl bg-cyan-500 hover:bg-cyan-400 text-xs sm:text-sm font-semibold text-slate-950 transition shadow-sm shadow-cyan-500/20"
                >
                  + Book Tomorrow
                </button>
              </div>
            </div>

            {/* Visual 7-Day Availability Heatmap */}
            <div className="rounded-2xl border border-slate-800/80 bg-slate-900/70 p-4 overflow-x-auto">
              <div className="flex items-center justify-between mb-3">
                <span className="text-xs font-semibold text-slate-200">7-Day Occupancy Heatmap</span>
                <div className="flex items-center gap-3 text-[11px] text-slate-400">
                  <span className="inline-flex items-center gap-1"><span className="h-2.5 w-2.5 rounded bg-emerald-500/40 border border-emerald-500/50" />Open</span>
                  <span className="inline-flex items-center gap-1"><span className="h-2.5 w-2.5 rounded bg-amber-500/40 border border-amber-500/50" />Sold Out</span>
                  <span className="inline-flex items-center gap-1"><span className="h-2.5 w-2.5 rounded bg-rose-500/40 border border-rose-500/50" />Oversell / Stop</span>
                </div>
              </div>
              <table className="w-full text-xs border-separate border-spacing-1.5 min-w-[560px]">
                <thead>
                  <tr>
                    <th className="text-left text-slate-400 font-medium px-2">Room</th>
                    {uniqueDates.map((d) => (
                      <th key={d} className="font-mono font-medium text-slate-400 text-center pb-1">
                        {d.slice(5)}
                      </th>
                    ))}
                  </tr>
                </thead>
                <tbody>
                  {uniqueRooms.map((rtCode) => (
                    <tr key={rtCode}>
                      <td className="font-mono font-semibold text-slate-200 px-2 whitespace-nowrap">{rtCode}</td>
                      {uniqueDates.map((d) => {
                        const cell = viewInventory.find((r) => r.roomTypeCode === rtCode && r.stayDate === d);
                        if (!cell) return <td key={d} />;
                        const style =
                          cell.stopSell || cell.availableQty < 0
                            ? "bg-rose-500/20 border-rose-500/40 text-rose-200"
                            : cell.availableQty === 0
                            ? "bg-amber-500/20 border-amber-500/40 text-amber-200"
                            : "bg-emerald-500/15 border-emerald-500/35 text-emerald-200";
                        return (
                          <td key={d} className={`rounded-lg border px-2 py-2 text-center font-mono tabular-nums ${style}`}>
                            <div className="font-bold text-sm leading-none">{cell.availableQty}</div>
                            <div className="text-[10px] opacity-75 mt-1">{cell.stopSell ? "STOP" : `v${cell.version}`}</div>
                          </td>
                        );
                      })}
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>

            {/* Room Filter Pills */}
            <div className="flex flex-wrap items-center gap-2">
              {["ALL", ...uniqueRooms].map((code) => (
                <button
                  key={code}
                  onClick={() => setRoomFilter(code)}
                  className={`px-3 py-1 rounded-full text-xs font-mono font-medium border transition ${
                    roomFilter === code
                      ? "bg-cyan-500/20 border-cyan-500/40 text-cyan-200"
                      : "bg-slate-900 border-slate-800 text-slate-400 hover:text-slate-200"
                  }`}
                >
                  {code}
                </button>
              ))}
            </div>

            {/* Nightly Inventory Table */}
            <div className="overflow-x-auto rounded-2xl border border-slate-800/80 bg-slate-900/50">
              <table className="w-full text-sm text-left min-w-[780px]">
                <thead className="bg-slate-900/90 text-slate-400 text-xs uppercase tracking-wider">
                  <tr>
                    <th className="px-4 py-3">Room</th>
                    <th className="px-4 py-3">Stay Date</th>
                    <th className="px-4 py-3 text-right">Supply</th>
                    <th className="px-4 py-3 text-right">Direct</th>
                    <th className="px-4 py-3 text-right">OTA</th>
                    <th className="px-4 py-3 text-right">Held</th>
                    <th className="px-4 py-3 text-right">Available</th>
                    <th className="px-4 py-3 text-right">BAR Rate</th>
                    <th className="px-4 py-3">Status</th>
                    <th className="px-4 py-3 text-right">Ver</th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-slate-800/70 tabular-nums">
                  {filteredInventory.map((r) => {
                    const rate = rateByKey.get(`${r.roomTypeId}:${r.stayDate}`);
                    return (
                      <tr key={r.id} className="hover:bg-slate-900/80 transition">
                        <td className="px-4 py-2.5 font-mono text-xs font-semibold text-white">{r.roomTypeCode}</td>
                        <td className="px-4 py-2.5 font-mono text-xs text-slate-300">{r.stayDate}</td>
                        <td className="px-4 py-2.5 text-right text-slate-300">{r.totalSellable}</td>
                        <td className="px-4 py-2.5 text-right text-slate-300">{r.confirmedDirect}</td>
                        <td className="px-4 py-2.5 text-right text-slate-300">{r.confirmedChannel}</td>
                        <td className="px-4 py-2.5 text-right text-cyan-300">{r.heldQty}</td>
                        <td
                          className={`px-4 py-2.5 text-right font-mono font-bold ${
                            r.availableQty < 0 ? "text-rose-400" : r.availableQty === 0 ? "text-amber-400" : "text-emerald-400"
                          }`}
                        >
                          {r.availableQty}
                        </td>
                        <td className="px-4 py-2.5 text-right font-mono text-xs text-slate-200">
                          {rate ? `${rate.currency} ${(rate.priceMinor / 100).toLocaleString()}` : "—"}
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
                            className={`px-2.5 py-0.5 rounded-full text-[11px] font-semibold border transition ${
                              r.stopSell
                                ? "bg-rose-500/20 border-rose-500/40 text-rose-300 hover:bg-rose-500/30"
                                : "bg-emerald-500/10 border-emerald-500/30 text-emerald-300 hover:bg-emerald-500/20"
                            }`}
                          >
                            {r.stopSell ? "STOP SELL" : "OPEN"}
                          </button>
                        </td>
                        <td className="px-4 py-2.5 text-right font-mono text-xs text-slate-400">v{r.version}</td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>

            {/* Reservations Table */}
            <div className="overflow-x-auto rounded-2xl border border-slate-800/80 bg-slate-900/50">
              <div className="px-4 py-3 border-b border-slate-800/70">
                <h3 className="text-sm font-semibold text-white">Recent Reservations</h3>
              </div>
              <table className="w-full text-sm text-left min-w-[560px]">
                <thead className="bg-slate-900/90 text-slate-400 text-xs uppercase tracking-wider">
                  <tr>
                    <th className="px-4 py-2.5">Confirmation</th>
                    <th className="px-4 py-2.5">Source</th>
                    <th className="px-4 py-2.5">Guest Ref</th>
                    <th className="px-4 py-2.5">Status</th>
                    <th className="px-4 py-2.5 text-right">Action</th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-slate-800/70">
                  {viewReservations.map((res) => (
                    <tr key={res.id} className="hover:bg-slate-900/80">
                      <td className="px-4 py-2.5 font-mono text-xs font-semibold text-cyan-300">{res.confirmationCode}</td>
                      <td className="px-4 py-2.5 text-xs">{res.source}</td>
                      <td className="px-4 py-2.5 text-xs text-slate-300">{res.guestRef}</td>
                      <td className="px-4 py-2.5">
                        <span
                          className={`px-2 py-0.5 rounded-full text-[11px] font-medium border ${
                            res.status === "CONFIRMED"
                              ? "bg-emerald-500/15 border-emerald-500/30 text-emerald-300"
                              : "bg-slate-800 border-slate-700 text-slate-400"
                          }`}
                        >
                          {res.status}
                        </span>
                      </td>
                      <td className="px-4 py-2.5 text-right">
                        {res.status === "CONFIRMED" && (
                          <button
                            onClick={() => cancelRes.mutate(res.id)}
                            className="text-xs px-2.5 py-1 rounded-lg border border-rose-500/40 text-rose-300 hover:bg-rose-950/60 transition"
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

        {/* TAB 3: CHANNEL SYNC */}
        {tab === "sync" && (
          <section aria-labelledby="sync-heading" className="space-y-6">
            <h2 id="sync-heading" className="sr-only">Channel Synchronization Health</h2>
            <div className="grid md:grid-cols-3 gap-4">
              {viewHealth.map((ch) => {
                const total = Math.max(1, ch.synced + ch.pending + ch.retrying + ch.dead);
                const pct = Math.round((ch.synced / total) * 100);
                const isOpen = ch.circuitState === "OPEN";
                const meta = CHANNEL_META[ch.channelCode];
                return (
                  <div
                    key={ch.channelCode}
                    className={`rounded-2xl border p-5 space-y-4 bg-slate-900/70 backdrop-blur ${
                      isOpen ? "border-rose-500/40" : "border-slate-800/80"
                    }`}
                  >
                    <div className="flex items-start justify-between gap-2">
                      <div>
                        <h3 className="font-semibold text-white">
                          {ch.channelCode} <span className="text-slate-400 font-normal text-sm">· {meta?.name}</span>
                        </h3>
                        <p className="text-[11px] text-slate-400 mt-0.5">{meta?.trait}</p>
                      </div>
                      <span
                        className={`shrink-0 inline-flex items-center gap-1.5 px-2.5 py-0.5 rounded-full text-[11px] font-mono font-semibold border ${
                          isOpen
                            ? "bg-rose-500/20 border-rose-500/40 text-rose-300"
                            : "bg-emerald-500/15 border-emerald-500/30 text-emerald-300"
                        }`}
                      >
                        <span className={`h-1.5 w-1.5 rounded-full ${isOpen ? "bg-rose-400" : "bg-emerald-400 animate-pulse-slow"}`} />
                        {ch.circuitState}
                      </span>
                    </div>

                    <div>
                      <div className="flex justify-between text-xs mb-1.5">
                        <span className="text-slate-400">Sync Convergence</span>
                        <span className="font-mono text-slate-200 tabular-nums">{pct}%</span>
                      </div>
                      <div className="h-2 w-full rounded-full bg-slate-800 overflow-hidden">
                        <div
                          className={`h-full rounded-full transition-all ${isOpen ? "bg-rose-500" : "bg-emerald-500"}`}
                          style={{ width: `${pct}%` }}
                        />
                      </div>
                    </div>

                    <dl className="grid grid-cols-2 gap-2.5 text-xs tabular-nums">
                      <div className="rounded-xl bg-slate-950/60 border border-slate-800/70 p-2.5">
                        <dt className="text-slate-400">Synced</dt>
                        <dd className="font-mono text-base font-semibold text-emerald-400">{ch.synced}</dd>
                      </div>
                      <div className="rounded-xl bg-slate-950/60 border border-slate-800/70 p-2.5">
                        <dt className="text-slate-400">Pending</dt>
                        <dd className="font-mono text-base font-semibold text-cyan-400">{ch.pending}</dd>
                      </div>
                      <div className="rounded-xl bg-slate-950/60 border border-slate-800/70 p-2.5">
                        <dt className="text-slate-400">Retrying</dt>
                        <dd className="font-mono text-base font-semibold text-amber-400">{ch.retrying}</dd>
                      </div>
                      <div className="rounded-xl bg-slate-950/60 border border-slate-800/70 p-2.5">
                        <dt className="text-slate-400">Dead / Lag</dt>
                        <dd className="font-mono text-base font-semibold text-rose-400">
                          {ch.dead} <span className="text-[11px] text-slate-400">/ v{ch.maxVersionLag}</span>
                        </dd>
                      </div>
                    </dl>

                    <button
                      onClick={() => reconcile.mutate(ch.channelCode)}
                      className="w-full inline-flex items-center justify-center gap-2 px-3 py-2 rounded-xl bg-slate-800 hover:bg-slate-700 border border-slate-700 text-xs sm:text-sm font-medium transition"
                    >
                      <RefreshCw className="w-3.5 h-3.5" aria-hidden="true" />
                      Run Reconciliation
                    </button>
                  </div>
                );
              })}
            </div>

            <div className="rounded-2xl border border-slate-800/80 bg-slate-900/70 p-5 overflow-x-auto">
              <h3 className="font-semibold text-white text-sm mb-3">Recent Reconciliation Runs</h3>
              {viewReconciliations.length === 0 ? (
                <p className="text-sm text-slate-400">No reconciliation runs recorded yet.</p>
              ) : (
                <table className="w-full text-sm text-left min-w-[520px] tabular-nums">
                  <thead className="text-slate-400 text-xs uppercase border-b border-slate-800">
                    <tr>
                      <th className="py-2 pr-4">Channel</th>
                      <th className="py-2 pr-4">Status</th>
                      <th className="py-2 pr-4 text-right">Checked</th>
                      <th className="py-2 pr-4 text-right">Drift</th>
                      <th className="py-2 pr-4 text-right">Repaired</th>
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-slate-800/70">
                    {viewReconciliations.slice(0, 10).map((run) => (
                      <tr key={run.id}>
                        <td className="py-2.5 pr-4 font-mono text-xs font-semibold text-white">{run.channelCode}</td>
                        <td className="py-2.5 pr-4">
                          <span className="px-2 py-0.5 rounded-full text-[11px] bg-emerald-500/15 text-emerald-300 border border-emerald-500/30">
                            {run.status}
                          </span>
                        </td>
                        <td className="py-2.5 pr-4 text-right font-mono">{run.checkedCount}</td>
                        <td className="py-2.5 pr-4 text-right font-mono text-amber-300">{run.driftCount}</td>
                        <td className="py-2.5 pr-4 text-right font-mono text-emerald-400">{run.repairedCount}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              )}
            </div>
          </section>
        )}

        {/* TAB 4: INCIDENTS & DLQ */}
        {tab === "incidents" && (
          <section aria-labelledby="inc-heading" className="grid lg:grid-cols-2 gap-5">
            <h2 id="inc-heading" className="sr-only">Oversell Incidents and Dead Letter Queue</h2>
            <div className="rounded-2xl border border-slate-800/80 bg-slate-900/70 p-5 space-y-3 min-w-0">
              <h3 className="font-semibold text-white text-sm">Oversell &amp; Conflict Incidents</h3>
              {viewIncidents.length === 0 ? (
                <p className="text-sm text-slate-400 flex items-center gap-2">
                  <CheckCircle2 className="w-4 h-4 text-emerald-400" aria-hidden="true" />
                  All clear — no open incidents.
                </p>
              ) : (
                <ul className="space-y-2.5">
                  {viewIncidents.map((inc) => (
                    <li key={inc.id} className="rounded-xl border border-slate-800 bg-slate-950/60 p-3.5 flex items-center justify-between gap-3 text-sm">
                      <div>
                        <p className="font-semibold text-rose-300 font-mono text-xs">
                          {inc.incidentType} · Deficit {inc.deficitQty}
                        </p>
                        <p className="text-xs text-slate-400 mt-0.5">
                          {inc.stayDate ?? "N/A"} · {inc.status}
                        </p>
                      </div>
                      {inc.status !== "RESOLVED" && (
                        <button
                          onClick={() => resolveInc.mutate(inc.id)}
                          className="px-3 py-1.5 rounded-lg bg-emerald-600 hover:bg-emerald-500 text-xs font-semibold text-white transition"
                        >
                          Resolve
                        </button>
                      )}
                    </li>
                  ))}
                </ul>
              )}
            </div>

            <div className="rounded-2xl border border-slate-800/80 bg-slate-900/70 p-5 space-y-3 min-w-0">
              <h3 className="font-semibold text-white text-sm">Dead-Letter Queue (DLQ)</h3>
              {viewDlq.length === 0 ? (
                <p className="text-sm text-slate-400">Queue empty.</p>
              ) : (
                <ul className="space-y-2.5">
                  {viewDlq.map((item) => (
                    <li key={item.id} className="rounded-xl border border-slate-800 bg-slate-950/60 p-3.5 flex items-center justify-between gap-3 text-sm">
                      <div className="min-w-0">
                        <p className="font-mono text-xs font-semibold text-white">
                          {item.channelCode} · <span className="text-amber-300">{item.reasonCode}</span>
                        </p>
                        <p className="text-xs text-slate-400 mt-0.5 truncate">
                          {item.errorMessage ?? "—"} ({item.status})
                        </p>
                      </div>
                      {item.status === "OPEN" && (
                        <button
                          onClick={() => replayDlq.mutate(item.id)}
                          className="shrink-0 px-3 py-1.5 rounded-lg bg-cyan-600 hover:bg-cyan-500 text-xs font-semibold text-white transition"
                        >
                          Replay
                        </button>
                      )}
                    </li>
                  ))}
                </ul>
              )}
            </div>

            <div className="lg:col-span-2 rounded-2xl border border-slate-800/80 bg-slate-900/70 p-5 space-y-4 min-w-0">
              <div className="flex flex-wrap items-center justify-between gap-3">
                <div>
                  <h3 className="font-semibold text-white text-sm">Inbound Webhook Inbox (Dedupe &amp; Tombstone Audit)</h3>
                  <p className="text-xs text-slate-400">Durable HMAC-verified partner events persisted before processing</p>
                </div>
                <label className="relative">
                  <Search className="h-3.5 w-3.5 text-slate-500 absolute left-3 top-1/2 -translate-y-1/2" aria-hidden="true" />
                  <input
                    type="search"
                    placeholder="Filter channel, ID, status..."
                    value={inboundFilter}
                    onChange={(e) => setInboundFilter(e.target.value)}
                    aria-label="Filter inbound webhook messages"
                    className="rounded-xl bg-slate-950 border border-slate-800 pl-8 pr-3 py-1.5 text-xs text-slate-200 placeholder:text-slate-500"
                  />
                </label>
              </div>
              <div className="overflow-x-auto">
                <table className="w-full text-sm text-left min-w-[680px]">
                  <thead className="text-slate-400 text-xs uppercase border-b border-slate-800">
                    <tr>
                      <th className="py-2 pr-4">Channel</th>
                      <th className="py-2 pr-4">Ext Reservation</th>
                      <th className="py-2 pr-4">Rev</th>
                      <th className="py-2 pr-4">Type</th>
                      <th className="py-2 pr-4">Status</th>
                      <th className="py-2 pr-4">Note</th>
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-slate-800/70">
                    {filteredInbound.slice(0, 15).map((m) => (
                      <tr key={m.id}>
                        <td className="py-2.5 pr-4 font-mono text-xs font-semibold text-white">{m.channelCode}</td>
                        <td className="py-2.5 pr-4 font-mono text-xs text-cyan-300">{m.externalReservationId}</td>
                        <td className="py-2.5 pr-4 font-mono text-xs">r{m.externalRevision}</td>
                        <td className="py-2.5 pr-4 text-xs">{m.eventType}</td>
                        <td className="py-2.5 pr-4">
                          <span
                            className={`px-2 py-0.5 rounded-full text-[11px] font-medium border ${
                              m.status === "PROCESSED"
                                ? "bg-emerald-500/15 border-emerald-500/30 text-emerald-300"
                                : m.status === "STALE_IGNORED"
                                ? "bg-amber-500/15 border-amber-500/30 text-amber-300"
                                : "bg-rose-500/15 border-rose-500/30 text-rose-300"
                            }`}
                          >
                            {m.status}
                          </span>
                        </td>
                        <td className="py-2.5 pr-4 text-xs text-slate-400">{m.errorReason ?? "—"}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </div>
          </section>
        )}

        {/* TAB 5: CHAOS CONTROLS */}
        {tab === "chaos" && (
          <section aria-labelledby="chaos-heading" className="space-y-6">
            <div>
              <h2 id="chaos-heading" className="text-lg font-semibold text-white">Chaos &amp; Failure Injection Lab</h2>
              <p className="text-xs text-slate-400">
                Intentionally break partner channels, inject drift, or send out-of-order webhooks to observe recovery
              </p>
            </div>

            <div className="grid md:grid-cols-3 gap-4">
              {Object.entries(viewFaults).map(([ch, fp]) => (
                <div
                  key={ch}
                  className={`rounded-2xl border bg-slate-900/70 p-5 space-y-4 ${
                    fp.offline ? "border-rose-500/40" : "border-slate-800/80"
                  }`}
                >
                  <div className="flex items-center justify-between">
                    <div>
                      <h3 className="font-mono font-semibold text-sm text-white">{ch}</h3>
                      <p className="text-[11px] text-slate-400">{CHANNEL_META[ch]?.name}</p>
                    </div>
                    <button
                      onClick={() => toggleFault.mutate({ ch, patch: { offline: !fp.offline } })}
                      className={`px-3 py-1 rounded-full text-xs font-semibold transition ${
                        fp.offline
                          ? "bg-rose-600 hover:bg-rose-500 text-white"
                          : "bg-emerald-600 hover:bg-emerald-500 text-white"
                      }`}
                    >
                      {fp.offline ? "OFFLINE · Restore" : "ONLINE · Kill"}
                    </button>
                  </div>

                  <div className="text-xs text-slate-300 space-y-3.5">
                    <label className="block space-y-1.5">
                      <span className="flex justify-between text-slate-400">
                        <span>Latency Injection</span>
                        <span className="font-mono text-slate-200 tabular-nums">{fp.latencyMs} ms</span>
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
                    <label className="block space-y-1.5">
                      <span className="flex justify-between text-slate-400">
                        <span>Error Rate (HTTP 502)</span>
                        <span className="font-mono text-slate-200 tabular-nums">{Math.round(fp.errorRate * 100)}%</span>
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
                        pushLog("DRIFT", `Corrupted ${ch} inventory to 99 — run reconciliation to repair`, "warn");
                        return;
                      }
                      nexusApi.injectDrift(ch, DEMO_ROOM_ID, isoPlusDays(1), 99)
                        .then(() => pushLog("DRIFT", `Injected drift (avail=99) into ${ch}`, "warn"));
                    }}
                    className="w-full py-2 rounded-xl bg-amber-600/80 hover:bg-amber-500 text-xs font-semibold text-white transition"
                  >
                    Corrupt Inventory (Drift = 99)
                  </button>
                </div>
              ))}
            </div>

            <div className="grid md:grid-cols-3 gap-4">
              <ScenarioCard
                title="Scenario B: Duplicate Webhook"
                desc="Sends the same externalEventId twice. Proves unique inbox constraint keeps exactly 1 logical reservation."
                cta="Emit Duplicate"
                tone="cyan"
                onRun={() => {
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
                    pushLog("WEBHOOK", "Scenario B: duplicate CREATE safely ignored (1 booking)", "info");
                    return;
                  }
                  nexusApi.emitScenario("CHANNEL_A", "DUPLICATE")
                    .then(() => pushLog("WEBHOOK", "Emitted duplicate CREATE webhook to CHANNEL_A", "info"));
                }}
              />
              <ScenarioCard
                title="Scenario C: Cancel Before Create"
                desc="Delivers CANCEL (rev 3) before stale CREATE (rev 1). Proves terminal tombstone stops zombie revival."
                cta="Run Out-of-Order"
                tone="amber"
                onRun={() => {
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
                    pushLog("WEBHOOK", "Scenario C: late CREATE blocked by CANCEL tombstone", "warn");
                    return;
                  }
                  nexusApi.emitScenario("CHANNEL_A", "OUT_OF_ORDER_CANCEL_FIRST")
                    .then(() => pushLog("WEBHOOK", "Emitted CANCEL(rev=3) before CREATE(rev=1)", "warn"));
                }}
              />
              <ScenarioCard
                title="Force-Accept OTA Oversell"
                desc="Simulates an OTA confirming 15 rooms when fewer remain. Forces negative ledger + incident + auto STOP_SELL."
                cta="Force Oversell (qty=15)"
                tone="rose"
                onRun={() => {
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
                    pushLog("OVERSELL", "Force-accepted qty=15; OPEN incident + auto STOP_SELL!", "error");
                    return;
                  }
                  nexusApi.emitScenario("CHANNEL_B", "CREATE", 15)
                    .then(() => pushLog("OVERSELL", "Emitted OTA booking qty=15 (auto STOP_SELL)", "error"));
                }}
              />
            </div>
          </section>
        )}
      </main>

      {/* Floating Toast Stack (zero layout shift!) */}
      {toast && (
        <div
          role="status"
          aria-live="polite"
          className={`fixed bottom-5 right-5 z-50 max-w-sm rounded-xl border px-4 py-3 text-xs font-medium shadow-2xl backdrop-blur-xl ${
            toast.level === "error"
              ? "border-rose-500/40 bg-rose-950/90 text-rose-100"
              : toast.level === "warn"
              ? "border-amber-500/40 bg-amber-950/90 text-amber-100"
              : toast.level === "success"
              ? "border-emerald-500/40 bg-emerald-950/90 text-emerald-100"
              : "border-cyan-500/40 bg-slate-900/95 text-cyan-100"
          }`}
        >
          {toast.msg}
        </div>
      )}
    </div>
  );
}

function KpiCard({
  icon: Icon,
  label,
  hint,
  value,
  tone,
}: {
  icon: typeof Activity;
  label: string;
  hint: string;
  value: number | string;
  tone: "emerald" | "rose" | "amber" | "cyan";
}) {
  const accent = {
    emerald: "text-emerald-400 bg-emerald-500/10 border-emerald-500/25",
    rose: "text-rose-400 bg-rose-500/10 border-rose-500/30",
    amber: "text-amber-400 bg-amber-500/10 border-amber-500/25",
    cyan: "text-cyan-400 bg-cyan-500/10 border-cyan-500/25",
  }[tone];

  return (
    <div className="rounded-2xl border border-slate-800/80 bg-slate-900/70 backdrop-blur p-4 sm:p-5 flex flex-col justify-between">
      <div className="flex items-center justify-between gap-2">
        <p className="text-[11px] font-semibold uppercase tracking-wider text-slate-400">{label}</p>
        <span className={`h-7 w-7 rounded-lg border flex items-center justify-center shrink-0 ${accent}`}>
          <Icon className="h-3.5 w-3.5" aria-hidden="true" />
        </span>
      </div>
      <p className={`mt-3 text-3xl font-bold font-mono tabular-nums ${accent.split(" ")[0]}`}>{value}</p>
      <p className="mt-1 text-[11px] text-slate-500 truncate">{hint}</p>
    </div>
  );
}

function ScenarioCard({
  title,
  desc,
  cta,
  tone,
  onRun,
}: {
  title: string;
  desc: string;
  cta: string;
  tone: "cyan" | "amber" | "rose";
  onRun: () => void;
}) {
  const btn = {
    cyan: "bg-cyan-600 hover:bg-cyan-500 text-white",
    amber: "bg-amber-600 hover:bg-amber-500 text-white",
    rose: "bg-rose-700 hover:bg-rose-600 text-white",
  }[tone];

  return (
    <div className="rounded-2xl border border-slate-800/80 bg-slate-900/70 p-5 flex flex-col justify-between gap-4">
      <div>
        <h3 className="text-sm font-semibold text-white">{title}</h3>
        <p className="text-xs text-slate-400 mt-1.5 leading-relaxed">{desc}</p>
      </div>
      <button onClick={onRun} className={`w-full py-2 rounded-xl text-xs font-semibold transition ${btn}`}>
        {cta}
      </button>
    </div>
  );
}
