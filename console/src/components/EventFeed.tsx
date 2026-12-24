export interface ActivityEntry {
  id: string;
  ts: string;
  level: "info" | "warn" | "error" | "success";
  source: string;
  message: string;
}

export function EventFeed({ entries }: { entries: ActivityEntry[] }) {
  const pill = {
    info: "bg-cyan-500/15 text-cyan-300 border-cyan-500/30",
    success: "bg-emerald-500/15 text-emerald-300 border-emerald-500/30",
    warn: "bg-amber-500/15 text-amber-300 border-amber-500/30",
    error: "bg-rose-500/15 text-rose-300 border-rose-500/30",
  };

  return (
    <div className="rounded-2xl border border-slate-800/80 bg-slate-900/70 backdrop-blur p-5 flex flex-col">
      <div className="flex items-center justify-between mb-3">
        <div>
          <h3 className="text-sm font-semibold text-white">Live Operations Stream</h3>
          <p className="text-xs text-slate-400">Recent ARI mutations, tombstones, alerts &amp; repairs</p>
        </div>
        <span className="text-[11px] font-mono text-slate-400 tabular-nums">{entries.length} events</span>
      </div>

      {entries.length === 0 ? (
        <p className="text-sm text-slate-400 py-8 text-center">No events recorded yet. Trigger an action from ARI or Chaos Controls.</p>
      ) : (
        <ul className="space-y-2 max-h-64 overflow-y-auto pr-1">
          {entries.slice(0, 12).map((ev) => (
            <li
              key={ev.id}
              className="flex items-start gap-3 rounded-xl border border-slate-800/70 bg-slate-950/60 px-3 py-2 text-xs"
            >
              <span className={`shrink-0 mt-0.5 px-1.5 py-0.5 rounded border font-mono text-[10px] font-semibold uppercase ${pill[ev.level]}`}>
                {ev.source}
              </span>
              <span className="text-slate-200 flex-1 leading-relaxed">{ev.message}</span>
              <span className="shrink-0 font-mono text-[10px] text-slate-500 tabular-nums">{ev.ts}</span>
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}
