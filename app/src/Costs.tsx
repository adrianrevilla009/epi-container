import { useState } from "react";
import { api, type ProjectCost } from "./api";
import { duration, ErrorNote, usePolling } from "./shared";

const dollars = (amount: number) =>
  amount.toLocaleString("en-US", { style: "currency", currency: "USD", minimumFractionDigits: 2, maximumFractionDigits: 4 });

const sum = (costs: ProjectCost[], of: (cost: ProjectCost) => number) => costs.reduce((total, cost) => total + of(cost), 0);

export function Costs() {
  const [days, setDays] = useState(30);
  const { value: costs, error } = usePolling(() => api.costs(days), 5000);
  return (
    <>
      <div className="title">
        <h1>Costs</h1>
        <label className="inline">
          Last
          <select value={days} onChange={(e) => setDays(Number(e.target.value))}>
            {[1, 7, 30, 90].map((n) => <option key={n} value={n}>{n === 1 ? "24 hours" : `${n} days`}</option>)}
          </select>
        </label>
      </div>
      <p>These are estimates. Containers on your own computer cost nothing. The AI cost is what Claude Code reported for its steps.</p>
      <ErrorNote text={error} />
      {costs?.length === 0 && <p>There were no runs in this time.</p>}
      {costs !== null && costs.length > 0 && (
        <div className="scroll">
          <table>
            <thead>
              <tr>
                <th>Project</th><th>Where</th><th className="number">Runs</th><th className="number">Running time</th>
                <th className="number">Containers</th><th className="number">AI</th><th className="number">Total</th>
              </tr>
            </thead>
            <tbody>
              {costs.map((cost) => (
                <tr key={`${cost.source} ${cost.runner}`}>
                  <td title={cost.source}>{cost.project}</td>
                  <td>{cost.runner}</td>
                  <td className="number">{cost.runs}</td>
                  <td className="number">{duration(cost.seconds)}</td>
                  <td className="number">{dollars(cost.containerCost)}</td>
                  <td className="number">{dollars(cost.aiCost)}</td>
                  <td className="number">{dollars(cost.containerCost + cost.aiCost)}</td>
                </tr>
              ))}
            </tbody>
            <tfoot>
              <tr>
                <th colSpan={2}>All projects</th>
                <td className="number">{sum(costs, (c) => c.runs)}</td>
                <td className="number">{duration(sum(costs, (c) => c.seconds))}</td>
                <td className="number">{dollars(sum(costs, (c) => c.containerCost))}</td>
                <td className="number">{dollars(sum(costs, (c) => c.aiCost))}</td>
                <td className="number">{dollars(sum(costs, (c) => c.containerCost + c.aiCost))}</td>
              </tr>
            </tfoot>
          </table>
        </div>
      )}
    </>
  );
}
