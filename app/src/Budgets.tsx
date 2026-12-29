import { useState, type FormEvent } from "react";
import { api, type Alert, type Budget } from "./api";
import { dateTime, dollars, ErrorNote, useAction, usePolling } from "./shared";

const EVERYTHING = "";

/** What may be spent in a month, and how much of it is used. */
export function Budgets() {
  const { value: budgets, error, reload } = usePolling(api.budgets, 5000);
  const { value: alerts } = usePolling(api.alerts, 10_000);
  const [adding, setAdding] = useState(false);
  const sending = useAction();
  const [sent, setSent] = useState(false);
  return (
    <section>
      <div className="title">
        <h2>Budgets for each month</h2>
        {!adding && <button onClick={() => setAdding(true)}>Set a budget</button>}
      </div>
      <p>
        You get an alert at 50, 80 and 100%, here and at the web address in the secret <code>EPI_ALERT_WEBHOOK</code>, such
        as one of Slack. <button className="link" disabled={sending.busy}
          onClick={() => void sending.act(async () => { setSent(false); await api.testAlert(); setSent(true); })}>Send a test</button>
        {sent && <span role="status"> It was sent.</span>}
      </p>
      <ErrorNote text={error ?? sending.error} />
      {adding && <Form onDone={() => { setAdding(false); reload(); }} />}
      {budgets?.map((budget) => <Row key={`${budget.workspace} ${budget.fixed}`} budget={budget} onChange={reload} />)}
      {alerts !== null && alerts.length > 0 && (
        <details>
          <summary>Alerts so far</summary>
          <ul>
            {alerts.map((alert) => (
              <li key={alert.id}>
                {dateTime(alert.at)}: {alert.text}{alert.problem && <span className="error"> Not sent. {alert.problem}</span>}
              </li>
            ))}
          </ul>
        </details>
      )}
    </section>
  );
}

function Form({ onDone }: { onDone: () => void }) {
  const { value: workspaces } = usePolling(api.workspaces, 60_000);
  const [workspace, setWorkspace] = useState(EVERYTHING);
  const [amount, setAmount] = useState("");
  const [stops, setStops] = useState(false);
  const { busy, error, act } = useAction();

  function save(event: FormEvent) {
    event.preventDefault();
    void act(async () => {
      await api.setBudget({ workspace: workspace === EVERYTHING ? null : workspace, dollars: Number(amount), stops });
      onDone();
    });
  }

  return (
    <form className="card" onSubmit={save}>
      <label>
        For
        <select value={workspace} onChange={(e) => setWorkspace(e.target.value)}>
          <option value={EVERYTHING}>Everything</option>
          {workspaces?.map(({ name }) => <option key={name} value={name}>{name}</option>)}
        </select>
      </label>
      <label>
        US dollars a month
        <input type="number" min={0.01} max={1_000_000} step="any" value={amount} required onChange={(e) => setAmount(e.target.value)} />
      </label>
      <label className="check">
        <input type="checkbox" checked={stops} onChange={(e) => setStops(e.target.checked)} />
        Stop at 100%
        <small>Nothing new starts then, and paid AI requests are refused. Machines that run go on, and so do your own models.</small>
      </label>
      <ErrorNote text={error} />
      <div className="actions">
        <button disabled={busy}>Save</button>
        <button type="button" className="second" onClick={onDone}>Back</button>
      </div>
    </form>
  );
}

function Row({ budget, onChange }: { budget: Budget; onChange: () => void }) {
  const { busy, error, act } = useAction();
  const name = budget.fixed ? "Limit from EPI_MONTHLY_SPEND" : budget.workspace ?? "Everything";
  return (
    <div className="card budget">
      <strong>{name}</strong>
      <span>{dollars(budget.spent)} of {dollars(budget.dollars)} ({budget.percent}%)</span>
      <meter aria-label={`Used by ${name}`} min={0} max={100} high={80} optimum={0} value={Math.min(100, budget.percent)} />
      <small>{budget.fixed ? "Nothing new starts at 100%" : budget.stops ? "Stops at 100%" : "Only alerts"}</small>
      {!budget.fixed && (
        <button className="plain" disabled={busy} onClick={() => void act(() => api.deleteBudget(budget.workspace).then(onChange))}>Remove</button>
      )}
      <ErrorNote text={error} />
    </div>
  );
}

/** Shows new alerts on every page until a person has seen them. */
export function AlertBanner() {
  const { value: alerts, reload } = usePolling(api.alerts, 15_000);
  const { busy, act } = useAction();
  const unseen: Alert[] = alerts?.filter((alert) => !alert.seen) ?? [];
  if (unseen.length === 0) return null;
  return (
    <div className="banner" role="alert">
      <div>{unseen.map((alert) => <p key={alert.id}>{alert.text}</p>)}</div>
      {unseen.some(({ percent }) => percent !== null) && <a href="#/costs">Costs</a>}
      {unseen.some(({ percent }) => percent === null) && <a href="#/triggers">Triggers</a>}
      <button className="second" disabled={busy} onClick={() => void act(() => api.markAlertsSeen(unseen[0].id).then(reload))}>OK</button>
    </div>
  );
}
