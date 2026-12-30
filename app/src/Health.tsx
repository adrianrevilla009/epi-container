import { useState } from "react";
import { api, type HealthHistory, type HealthPart, type HealthSlot, type Outage } from "./api";
import { axisTime, Chart, count, roundUpTime, slotName, Tile, type Series } from "./charts";
import { Middleware } from "./Middleware";
import { dateTime, duration, ErrorNote, usePolling } from "./shared";

/** How Epi itself is, and what went through its gateway, in the last hours or days. */
export function Health({ middleware }: { middleware: boolean }) {
  const [days, setDays] = useState(1);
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
      <nav className="sections">
        <a href="#/health" aria-current={middleware ? undefined : "page"}>Epi</a>
        <a href="#/health/middleware" aria-current={middleware ? "page" : undefined}>Middleware</a>
      </nav>
      {middleware ? <Middleware days={days} /> : <Itself days={days} />}
    </>
  );
}

function Itself({ days }: { days: number }) {
  const { value: now, error } = usePolling(api.health, 5000);
  const { value: loaded, error: historyError } = usePolling(async () => ({ days, history: await api.healthHistory(days) }), 15_000, undefined, days);
  const history = loaded?.history;
  const problems = now?.parts.filter((part) => part.problem !== null) ?? [];
  return (
    <>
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

const ENDS: Series<HealthSlot>[] = [
  { name: "Failed", tone: "bad", of: (slot) => slot.failed },
  { name: "Succeeded", tone: "main", of: (slot) => slot.succeeded },
  { name: "Cancelled", tone: "other", of: (slot) => slot.cancelled },
];
const STARTS: Series<HealthSlot>[] = [{ name: "To start", tone: "main", of: (slot) => slot.startSeconds }];
const AT_ONCE: Series<HealthSlot>[] = [{ name: "At once", tone: "main", of: (slot) => slot.atOnce }];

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
