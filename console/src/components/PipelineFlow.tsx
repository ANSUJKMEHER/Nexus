import type { ChannelHealthView } from "../api";
import { ArrowRight, Database, Layers, Radio, Server, ShieldCheck } from "lucide-react";

interface Props {
  health: ChannelHealthView[];
  pendingOutbox: number;
  openIncidents: number;
}

export function PipelineFlow({ health, pendingOutbox, openIncidents }: Props) {
  const byCode = new Map(health.map((h) => [h.channelCode, h]));
  const chA = byCode.get("CHANNEL_A");
  const chB = byCode.get("CHANNEL_B");
  const chC = byCode.get("CHANNEL_C");

  return (
    <div className="rounded-2xl border border-slate-800/80 bg-slate-900/70 backdrop-blur p-5">
      <div className="flex flex-wrap items-center justify-between gap-2 mb-5">
        <div>
          <h3 className="text-sm font-semibold text-white">Live Distribution Pipeline</h3>
          <p className="text-xs text-slate-400">
            End-to-end ARI write path with isolated schemas and non-blocking partner dispatch
          </p>
        </div>
        <span className="inline-flex items-center gap-1.5 rounded-full border border-emerald-500/30 bg-emerald-500/10 px-2.5 py-1 text-[11px] font-medium text-emerald-300">
          <span className="h-1.5 w-1.5 rounded-full bg-emerald-400 animate-pulse-slow" />
          At-Least-Once + Version Fenced
        </span>
      </div>

      <div className="grid grid-cols-1 md:grid-cols-[1fr_auto_1fr_auto_1fr_auto_1.25fr] items-center gap-3">
        <StageCard
          icon={ShieldCheck}
          title="Nexus Core"
          subtitle="core.* schema"
          metric={openIncidents > 0 ? `${openIncidents} oversell alert` : "Atomic locks OK"}
          tone={openIncidents > 0 ? "rose" : "emerald"}
        />
        <Connector />
        <StageCard
          icon={Database}
          title="Outbox + PG 17"
          subtitle="SKIP LOCKED"
          metric={`${pendingOutbox} pending`}
          tone={pendingOutbox > 5 ? "amber" : "cyan"}
        />
        <Connector />
        <StageCard
          icon={Radio}
          title="Kafka KRaft"
          subtitle="inventory/rate.v1"
          metric="Coalescing active"
          tone="cyan"
        />
        <Connector />
        <div className="space-y-2">
          {[
            { code: "CHANNEL_A", label: "AeroStay · Versioned", state: chA?.circuitState ?? "CLOSED", lag: chA?.maxVersionLag ?? 0 },
            { code: "CHANNEL_B", label: "LegacyTrips · Blind 5/s", state: chB?.circuitState ?? "OPEN", lag: chB?.maxVersionLag ?? 0 },
            { code: "CHANNEL_C", label: "FlashBeds · Flaky", state: chC?.circuitState ?? "CLOSED", lag: chC?.maxVersionLag ?? 0 },
          ].map((ch) => {
            const isOpen = ch.state === "OPEN";
            return (
              <div
                key={ch.code}
                className={`flex items-center justify-between gap-2 rounded-xl border px-3 py-2 text-xs transition ${
                  isOpen
                    ? "border-rose-500/40 bg-rose-950/30 text-rose-200"
                    : "border-slate-700/80 bg-slate-950/60 text-slate-200"
                }`}
              >
                <div className="flex items-center gap-2 min-w-0">
                  <Server className="h-3.5 w-3.5 shrink-0 opacity-80" aria-hidden="true" />
                  <div className="truncate">
                    <div className="font-mono font-semibold text-[11px]">{ch.code}</div>
                    <div className="text-[10px] text-slate-400 truncate">{ch.label}</div>
                  </div>
                </div>
                <div className="text-right shrink-0">
                  <span
                    className={`inline-flex items-center gap-1 rounded px-1.5 py-0.5 font-mono text-[10px] font-semibold ${
                      isOpen ? "bg-rose-500/20 text-rose-300" : "bg-emerald-500/20 text-emerald-300"
                    }`}
                  >
                    <span className={`h-1.5 w-1.5 rounded-full ${isOpen ? "bg-rose-400" : "bg-emerald-400 animate-pulse-slow"}`} />
                    {ch.state}
                  </span>
                  <div className="text-[10px] font-mono text-slate-400 mt-0.5">lag v{ch.lag}</div>
                </div>
              </div>
            );
          })}
        </div>
      </div>

      <div className="mt-4 pt-3 border-t border-slate-800/70 flex flex-wrap items-center gap-4 text-[11px] text-slate-400">
        <span className="inline-flex items-center gap-1.5">
          <Layers className="h-3.5 w-3.5 text-cyan-400" aria-hidden="true" />
          Separate DB roles: <code className="font-mono text-slate-300">core_user</code> / <code className="font-mono text-slate-300">dist_user</code>
        </span>
        <span>30s single-flight dispatch leases</span>
        <span>Resilience4j CB · RateLimiter · Bulkhead</span>
      </div>
    </div>
  );
}

function Connector() {
  return (
    <div className="hidden md:flex items-center justify-center text-slate-600" aria-hidden="true">
      <ArrowRight className="h-4 w-4" />
    </div>
  );
}

function StageCard({
  icon: Icon,
  title,
  subtitle,
  metric,
  tone,
}: {
  icon: typeof Database;
  title: string;
  subtitle: string;
  metric: string;
  tone: "emerald" | "cyan" | "amber" | "rose";
}) {
  const toneStyles = {
    emerald: "border-emerald-500/30 bg-emerald-950/20 text-emerald-300",
    cyan: "border-cyan-500/30 bg-cyan-950/20 text-cyan-300",
    amber: "border-amber-500/30 bg-amber-950/20 text-amber-300",
    rose: "border-rose-500/40 bg-rose-950/25 text-rose-300",
  }[tone];

  return (
    <div className={`rounded-xl border p-3.5 ${toneStyles}`}>
      <div className="flex items-center gap-2">
        <Icon className="h-4 w-4 shrink-0" aria-hidden="true" />
        <span className="text-xs font-semibold text-white">{title}</span>
      </div>
      <p className="mt-1 text-[11px] font-mono text-slate-400">{subtitle}</p>
      <p className="mt-2 text-[11px] font-medium tabular-nums">{metric}</p>
    </div>
  );
}
