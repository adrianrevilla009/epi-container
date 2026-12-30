import { useState, type ReactNode } from "react";
import { api, type HealthHistory, type HealthPart, type HealthSlot, type Outage } from "./api";
import { dateTime, duration, ErrorNote, usePolling } from "./shared";

/** Whether Epi works, and how it was in the last hours or days. */
export function Health() {
  const [days, setDays] = useState(1);
  const { value: now, error } = usePolling(api.health, 5000);
  const { value: loaded, error: historyError } = usePolling(async () => ({ days, history: await api.healthHistory(days) }), 15_000, undefined, days);
  const history = loaded?.history;
  const problems = now?.parts.filter((part) => part.problem !== null) ?? [];
  return (
    <>
      <div className="title">
        <h1>Health</h1>
        <label className="inline">
          Last
          <select value={days} onChange={(e) => setDays(Number(e.target.value))}>
            {[1, 7, 30].map((n) => <option key={n} value={n}>{n === 1 ? "24 hours" : `${n} days`}</option>)}
          </select>
        </label>
      </div>
      <ErrorNote text={error ?? historyError} />
      {now !== null && (now.checkedAt === null
        ? <p>Epi has just started, and tries its parts in a few seconds.</p>
        : (
          <p className="verdict" role="status">
            {problems.length === 0
              ? <span className="status good">✓ Everything works</span>
              : <span className="status bad">✕ {problems.length === 1 ? "1 problem" : `${problems.length} problems`}</span>}
            <small>Looked at {new Date(now.checkedAt).toLocaleTimeString()}</small>
          </p>
        ))}
      <div className={loaded !== null && loaded.days !== days ? "stale" : undefined}>
        {now !== null && now.parts.length > 0 && <Parts parts={now.parts} history={history} />}
        {history && (
          <p className="legend">
            <span><i className="main" />Worked</span><span><i className="bad" />Had a problem</span>
            <span><i className="off" />Epi was not running, or did not look yet</span>
          </p>
        )}
        {history && <Work history={history} />}
      </div>
    </>
  );
}

function Parts({ parts, history }: { parts: HealthPart[]; history?: HealthHistory }) {
  return (
    <div className="scroll">
      <table className="parts">
        <thead>
          <tr><th>Part</th><th>Now</th><th className="wide">In this time</th><th className="number">Worked</th></tr>
        </thead>
        <tbody>
          {parts.map((part) => (
            <tr key={part.name}>
              <td className="part">
                {part.title}
                {part.problem !== null && (
                  <p className="error">{part.problem}. {part.effect}</p>
                )}
              </td>
              <td>
                {part.problem === null
                  ? <span className="status good" title={`Answered in ${part.milliseconds} ms`}>✓ Works</span>
                  : <span className="status bad" title={`Since ${dateTime(part.since!)}`}>✕ Problem</span>}
              </td>
              <td>{history && <Strip part={part} history={history} />}</td>
              <td className="number">{history && worked(part.name, history)}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

interface Period {
  from: number;
  to: number;
  kind: "bad" | "unknown";
  text: string;
}

/** When a part had a problem, and when nobody looked because Epi was not running or did not do this yet. */
function periods(part: string, history: HealthHistory): { start: number; end: number; all: Period[] } {
  const start = Date.parse(history.since);
  const end = Date.now();
  const period = (outage: Outage, kind: Period["kind"]): Period => ({
    from: Math.max(start, Date.parse(outage.startedAt)),
    to: outage.endedAt === null ? end : Math.min(end, Date.parse(outage.endedAt)),
    kind,
    text: `${outage.problem}, from ${dateTime(outage.startedAt)}${outage.endedAt === null ? "" : ` to ${dateTime(outage.endedAt)}`}`,
  });
  const all = history.outages.filter((outage) => outage.part === "epi").map((outage) => period(outage, "unknown"));
  const first = history.checkedSince === null ? end : Date.parse(history.checkedSince);
  if (first > start) {
    all.push({ from: start, to: Math.min(first, end), kind: "unknown", text: `Epi did not look before ${dateTime(new Date(first).toISOString())}` });
  }
  all.push(...history.outages.filter((outage) => outage.part === part).map((outage) => period(outage, "bad")));
  return { start, end, all };
}

function Strip({ part, history }: { part: HealthPart; history: HealthHistory }) {
  const { start, end, all } = periods(part.name, history);
  const bad = all.filter((period) => period.kind === "bad").length;
  return (
    <div className="strip" role="img" aria-label={bad === 0 ? "No problem in this time" : `${bad === 1 ? "1 problem" : `${bad} problems`} in this time`}>
      {all.map((period, i) => (
        <span key={i} className={period.kind} title={period.text}
          style={{ left: `${((period.from - start) / (end - start)) * 100}%`, width: `${((period.to - period.from) / (end - start)) * 100}%` }} />
      ))}
    </div>
  );
}

/** @returns the share of the time in which Epi looked, never rounded up to 100% */
function worked(part: string, history: HealthHistory): string {
  const { start, end, all } = periods(part, history);
  const sum = (kind: Period["kind"]) => all.filter((p) => p.kind === kind).reduce((total, p) => total + Math.max(0, p.to - p.from), 0);
  const looked = end - start - sum("unknown");
  if (looked <= 0) return "–";
  const share = Math.max(0, 1 - sum("bad") / looked);
  return share === 1 ? "100%" : `${(Math.floor(share * 1000) / 10).toFixed(1)}%`;
}

interface Series {
  name: string;
  /** A colour of styles.css. */
  tone: "main" | "bad" | "other";
  of: (slot: HealthSlot) => number | null;
}

const ENDS: Series[] = [
  { name: "Failed", tone: "bad", of: (slot) => slot.failed },
  { name: "Succeeded", tone: "main", of: (slot) => slot.succeeded },
  { name: "Cancelled", tone: "other", of: (slot) => slot.cancelled },
];
const STARTS: Series[] = [{ name: "To start", tone: "main", of: (slot) => slot.startSeconds }];
const AT_ONCE: Series[] = [{ name: "At once", tone: "main", of: (slot) => slot.atOnce }];

const count = (n: number) => String(n);

function Work({ history }: { history: HealthHistory }) {
  const { slots, failures } = history;
  const sum = (of: (slot: HealthSlot) => number) => slots.reduce((total, slot) => total + of(slot), 0);
  const failed = sum((slot) => slot.failed);
  const over = failed + sum((slot) => slot.succeeded);
  return (
    <>
      <section>
        <h2>Runs and workspaces</h2>
        <div className="tiles">
          <Tile name="Ended" value={count(over + sum((slot) => slot.cancelled))} />
          <Tile name="Failed" value={count(failed)} note={over === 0 ? undefined : `${Math.round((failed / over) * 100)}% of those not cancelled`} />
          <Tile name="Time to start" value={history.startSeconds === null ? "–" : duration(history.startSeconds)} note="median" />
          <Tile name="At once, at most" value={count(Math.max(...slots.map((slot) => slot.atOnce)))} />
        </div>
        <div className="charts">
          <Chart title="How they ended" slots={slots} series={ENDS} show={count} />
          <Chart title="Time to start (median)" slots={slots} series={STARTS} show={duration} end={roundUpTime} axis={axisTime} />
          <Chart title="Containers at once, at most" slots={slots} series={AT_ONCE} show={count} />
        </div>
        <details>
          <summary>The same as a table</summary>
          <div className="scroll">
            <table>
              <thead>
                <tr>
                  <th>From</th><th className="number">Succeeded</th><th className="number">Failed</th><th className="number">Cancelled</th>
                  <th className="number">Time to start</th><th className="number">At once</th>
                </tr>
              </thead>
              <tbody>
                {slots.map((slot) => (
                  <tr key={slot.from}>
                    <td>{slotName(slot)}</td><td className="number">{slot.succeeded}</td><td className="number">{slot.failed}</td>
                    <td className="number">{slot.cancelled}</td>
                    <td className="number">{slot.startSeconds === null ? "–" : duration(slot.startSeconds)}</td>
                    <td className="number">{slot.atOnce}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </details>
      </section>
      <section>
        <h2>Newest failures</h2>
        {failures.length === 0 ? <p>Nothing failed in this time.</p> : (
          <div className="scroll">
            <table>
              <thead><tr><th>When</th><th>Project</th><th>Workflow</th><th className="wide">Reason</th></tr></thead>
              <tbody>
                {failures.map((failure) => (
                  <tr key={failure.run}>
                    <td><a href={`#/runs/${failure.run}`}>{dateTime(failure.at)}</a></td>
                    <td>{failure.project}</td><td>{failure.workflow}</td><td className="reason">{failure.reason}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </section>
    </>
  );
}

function Tile({ name, value, note }: { name: string; value: string; note?: string }) {
  return <div className="tile"><span>{name}</span><strong>{value}</strong>{note && <span>{note}</span>}</div>;
}

const isDay = (slot: HealthSlot) => Date.parse(slot.to) - Date.parse(slot.from) > 7_200_000;

/** Short under the chart, and with the day of the week in a tooltip. */
function slotName(slot: HealthSlot, short = false): string {
  const from = new Date(slot.from);
  if (isDay(slot)) return from.toLocaleDateString(undefined, short ? { day: "numeric", month: "short" } : { weekday: "short", day: "numeric", month: "short" });
  const time = from.toLocaleTimeString(undefined, { timeStyle: "short" });
  return short ? time : `${from.toLocaleDateString(undefined, { weekday: "short" })} ${time}`;
}

/** @returns the end of the axis: 1, 2 or 5 with zeros, and even, so that its middle is a whole number too */
function roundUp(most: number): number {
  for (let size = 1; ; size *= 10) {
    for (const step of [2, 4, 10]) if (most <= step * size) return step * size;
  }
}

/** The same for a time, in seconds. */
function roundUpTime(most: number): number {
  return [2, 10, 20, 60, 120, 240, 600, 1200, 3600].find((limit) => most <= limit) ?? Math.ceil(most / 7200) * 7200;
}

const axisTime = (seconds: number) => (seconds < 60 ? `${seconds} s` : seconds < 7200 ? `${seconds / 60} min` : `${seconds / 3600} h`);

/** Columns over time, one on the other if there are several series. */
function Chart({ title, slots, series, show, end = roundUp, axis = show }: {
  title: string;
  slots: HealthSlot[];
  series: Series[];
  show: (n: number) => string;
  end?: (most: number) => number;
  axis?: (n: number) => string;
}): ReactNode {
  const [active, setActive] = useState<number | null>(null);
  const total = (slot: HealthSlot) => series.reduce((sum, each) => sum + (each.of(slot) ?? 0), 0);
  const top = end(Math.max(...slots.map(total)));
  const labelled = Math.ceil(slots.length / 4);
  const shown = active === null ? undefined : slots[active];
  return (
    <figure className="chart">
      <figcaption>{title}</figcaption>
      {series.length > 1 && (
        <div className="legend">{series.map((each) => <span key={each.name}><i className={each.tone} />{each.name}</span>)}</div>
      )}
      <div className="plot" onPointerLeave={() => setActive(null)}>
        {[top, top / 2, 0].map((value) => (
          <div key={value} className="grid" style={{ bottom: `${(value / top) * 100}%` }}><span>{axis(value)}</span></div>
        ))}
        <div className="columns">
          {slots.map((slot, i) => (
            <div key={slot.from} className={`column${i === active ? " active" : ""}`} tabIndex={0} role="img"
              aria-label={`${slotName(slot)}: ${series.map((each) => `${each.name} ${text(each.of(slot), show)}`).join(", ")}`}
              onPointerEnter={() => setActive(i)} onFocus={() => setActive(i)} onBlur={() => setActive(null)}>
              {series.map((each) => {
                const value = each.of(slot) ?? 0;
                return value > 0 && <span key={each.name} className={each.tone} style={{ height: `${(value / top) * 100}%` }} />;
              }).reverse()}
            </div>
          ))}
        </div>
        {shown && active !== null && (
          <div className="tip" style={active < slots.length / 2 ? { left: `${((active + 1) / slots.length) * 100}%` } : { right: `${(1 - active / slots.length) * 100}%` }}>
            <span>{slotName(shown)}</span>
            {series.map((each) => <div key={each.name}><i className={each.tone} /><strong>{text(each.of(shown), show)}</strong> {each.name}</div>)}
          </div>
        )}
      </div>
      <div className="axis">
        {slots.map((slot, i) => i % labelled === 0 && (
          <span key={slot.from} style={{ left: `${(i / slots.length) * 100}%` }}>{slotName(slot, true)}</span>
        ))}
      </div>
    </figure>
  );
}

const text = (value: number | null, show: (n: number) => string) => (value === null ? "None" : show(value));
