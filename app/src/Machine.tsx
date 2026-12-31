import { useState } from "react";
import { api, type MachineUsage, type UsageSlot } from "./api";
import { Chart, count, millis, slotName, Tile, type Series } from "./charts";
import { ErrorNote, usePolling } from "./shared";
import { percent } from "./Middleware";

const GB = 2 ** 30;
const CPU: Series<UsageSlot>[] = [{ name: "CPUs", tone: "main", of: (slot) => slot.cpu }];
const MEMORY: Series<UsageSlot>[] = [{ name: "Memory", tone: "main", of: (slot) => slot.memoryBytes }];
const DISK: Series<UsageSlot>[] = [{ name: "Disk", tone: "main", of: (slot) => slot.diskBytes }];

const round = (n: number, digits: number) => String(Number(n.toFixed(digits)));
const cpus = (n: number) => round(n, n < 1 ? 2 : 1);
const size = (bytes: number) => bytes < GB ? `${round(bytes / 2 ** 20, 0)} MB` : `${round(bytes / GB, bytes < 10 * GB ? 1 : 0)} GB`;

/** What the container of a workspace or run uses of its CPU, memory and disk. */
export function Machine({ kind, id, over = false }: { kind: "workspaces" | "runs"; id: string; over?: boolean }) {
  const [hours, setHours] = useState(1);
  const { value: usage, error } = usePolling(() => api.usage(kind, id, hours), 15_000, () => over, `${id} ${hours} ${over}`);
  if (usage === null || usage.now === null) {
    return <ErrorNote text={error} />;
  }
  return (
    <section aria-label="Machine">
      <div className="title">
        <h2>Machine</h2>
        <label className="inline">
          Last
          <select value={hours} onChange={(e) => setHours(Number(e.target.value))}>
            <option value={1}>hour</option><option value={24}>24 hours</option><option value={168}>7 days</option>
          </select>
        </label>
      </div>
      <ErrorNote text={error} />
      <Numbers now={usage.now} over={over} />
      <Graphs usage={usage} now={usage.now} />
    </section>
  );
}

type Now = NonNullable<MachineUsage["now"]>;

function Numbers({ now, over }: { now: Now; over: boolean }) {
  return (
    <div className="tiles">
      <Tile name={over ? "CPU at the end" : "CPU"} value={now.cpu === null ? "–" : percent(now.cpu, now.cpuLimit)} note={`of ${cpus(now.cpuLimit)}`} />
      <Tile name={over ? "Memory at the end" : "Memory"} value={percent(now.memoryBytes, now.memoryLimitBytes)}
        note={`${size(now.memoryBytes)} of ${size(now.memoryLimitBytes)}`} />
      <Tile name="Disk" value={percent(now.diskBytes, now.diskTotalBytes)}
        note={`${size(now.diskBytes)} of ${size(now.diskTotalBytes)}${now.ownDisk ? "" : ", with everything on this computer"}`} />
    </div>
  );
}

/** Every graph ends at the limit, so that its height says how near it is. */
function Graphs({ usage: { slots }, now }: { usage: MachineUsage; now: Now }) {
  const upTo = (limit: number) => (most: number) => Math.max(most, limit) || 1;
  return (
    <>
      <div className="charts">
        <Chart title="CPUs in use" slots={slots} series={CPU} show={cpus} end={upTo(now.cpuLimit)} lines />
        <Chart title="Memory, at most" slots={slots} series={MEMORY} show={size} end={upTo(now.memoryLimitBytes)} lines />
        <Chart title="Disk" slots={slots} series={DISK} show={size} end={upTo(now.diskTotalBytes)} lines />
      </div>
      <details>
        <summary>The graphs as a table</summary>
        <div className="scroll">
          <table>
            <thead><tr><th>From</th><th className="number">CPUs</th><th className="number">Memory</th><th className="number">Disk</th></tr></thead>
            <tbody>
              {slots.filter((slot) => slot.memoryBytes !== null).map((slot) => (
                <tr key={slot.from}>
                  <td>{slotName(slot)}</td><td className="number">{slot.cpu === null ? "–" : cpus(slot.cpu)}</td>
                  <td className="number">{size(slot.memoryBytes!)}</td><td className="number">{size(slot.diskBytes!)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </details>
    </>
  );
}

/** What a workspace sent through the gateway. The page Health has the same for everything. */
export function ThroughTheGateway({ workspace }: { workspace: string }) {
  const { value: traffic, error } = usePolling(() => api.traffic(1, workspace), 15_000, undefined, workspace);
  if (traffic === null) {
    return <ErrorNote text={error} />;
  }
  const { ai, network } = traffic;
  return (
    <section aria-label="Through the gateway">
      <h2>Through the gateway <small>in the last 24 hours</small></h2>
      <div className="tiles">
        <Tile name="AI requests" value={count(ai.requests)} note={ai.requests === 0 ? undefined : `${percent(ai.failed, ai.failed + ai.answered)} failed`} />
        <Tile name="Until the first word" value={ai.first ? millis(ai.first.p50) : "–"} note={ai.first ? `median, 95% in ${millis(ai.first.p95)}` : undefined} />
        <Tile name="With something hidden" value={count(ai.hidden)} note="AI requests" />
        <Tile name="Connections" value={count(network.opened)} note={`${count(network.blocked)} blocked, ${count(network.failed)} failed`} />
      </div>
    </section>
  );
}
