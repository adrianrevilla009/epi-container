import { useState, type FormEvent } from "react";
import { api, ApprovalNeeded, type Workspace } from "./api";
import { Secrets } from "./Secrets";
import { duration, ErrorNote, useAction, usePolling } from "./shared";

export function Workspaces() {
  const { value: workspaces, error, reload } = usePolling(api.workspaces, 2000);
  const [adding, setAdding] = useState(false);
  return (
    <>
      <div className="title">
        <h1>Workspaces</h1>
        {!adding && <button onClick={() => setAdding(true)}>New workspace</button>}
      </div>
      <ErrorNote text={error} />
      {adding && <New onDone={() => { setAdding(false); reload(); }} />}
      {workspaces?.length === 0 && !adding && (
        <p>A workspace is a machine for one repository, with its tools and AI configuration, that you work in.</p>
      )}
      {workspaces?.map((workspace) => <Card key={workspace.name} workspace={workspace} onChange={reload} />)}
    </>
  );
}

function New({ onDone }: { onDone: () => void }) {
  const { value: runners } = usePolling(api.runners, 60_000);
  const [name, setName] = useState("");
  const [url, setUrl] = useState("");
  const [branch, setBranch] = useState("");
  const [chosen, setRunner] = useState("");
  const runner = chosen || (runners?.includes("local") === false ? runners[0] : "local");
  const [idle, setIdle] = useState("30");
  const [root, setRoot] = useState(false);
  const { busy, error, act } = useAction();

  function save(event: FormEvent) {
    event.preventDefault();
    void act(async () => {
      await api.createWorkspace({ name, url, branch, runner, idleSeconds: Number(idle) * 60, root });
      onDone();
    });
  }

  return (
    <form className="card" onSubmit={save}>
      <label>
        Name <small>Small letters, digits and "-"</small>
        <input value={name} pattern="[a-z0-9][a-z0-9\-]{0,39}" required onChange={(e) => setName(e.target.value)} />
      </label>
      <label>
        Git address
        <input type="url" placeholder="https://github.com/you/project" value={url} required
          onChange={(e) => setUrl(e.target.value)} />
      </label>
      <label>
        Branch or tag <small>Leave empty for the default branch</small>
        <input value={branch} onChange={(e) => setBranch(e.target.value)} />
      </label>
      {runners && runners.length > 1 && (
        <label>
          Where
          <select value={runner} onChange={(e) => setRunner(e.target.value)}>
            {runners.map((each) => <option key={each}>{each}</option>)}
          </select>
        </label>
      )}
      <label>
        Stop after this many minutes without use
        <input type="number" min={1} max={10080} value={idle} required onChange={(e) => setIdle(e.target.value)} />
      </label>
      <label className="check">
        <input type="checkbox" checked={root} onChange={(e) => setRoot(e.target.checked)} />
        Root and Docker
        <small>What runs in the machine can then take control of the computer it is on. Only for repositories you trust.</small>
      </label>
      <ErrorNote text={error} />
      <div className="actions">
        <button disabled={busy}>Save</button>
        <button type="button" className="second" onClick={onDone}>Back</button>
      </div>
    </form>
  );
}

function Card({ workspace, onChange }: { workspace: Workspace; onChange: () => void }) {
  const [approval, setApproval] = useState<ApprovalNeeded | null>(null);
  const [removing, setRemoving] = useState(false);
  const [secrets, setSecrets] = useState(false);
  const { busy, error, act } = useAction();
  const { name, state } = workspace;

  async function start() {
    try {
      await api.startWorkspace(name);
      setApproval(null);
    } catch (e) {
      if (!(e instanceof ApprovalNeeded)) throw e;
      setApproval(e);
    }
    onChange();
  }

  async function approveAndStart(requests: string[]) {
    await api.approve({ source: workspace.url.replace(/\.git$/, ""), requests });
    await start();
  }

  return (
    <section className="card">
      <h2>{name}</h2>
      <p className="facts">
        <span>{workspace.url}{workspace.branch && ` (${workspace.branch})`}</span>
        <span>{workspace.runner}</span>
        {workspace.root && <span>Root and Docker</span>}
        <span>Stops after {duration(workspace.idleSeconds)} without use</span>
        <span className={`status ${state === "RUNNING" ? "good" : state === "STOPPED" ? "quiet" : "active"}`}>
          {state.charAt(0) + state.slice(1).toLowerCase()}
        </span>
      </p>
      {workspace.problem && state === "STOPPED" && <p className="error">{workspace.problem}</p>}
      {approval && (
        <>
          <p>The machine could then do the following. Everything else stays blocked.</p>
          <ul className="requests">{approval.requests.map((line) => <li key={line}>{line}</li>)}</ul>
        </>
      )}
      <ErrorNote text={error} />
      {secrets && <Secrets workspace={name} />}
      <div className="actions">
        {approval ? (
          <>
            <button disabled={busy} onClick={() => void act(() => approveAndStart(approval.requests))}>Approve and start</button>
            <button className="second" onClick={() => setApproval(null)}>Back</button>
          </>
        ) : (
          <>
            {state === "STOPPED" && <button disabled={busy} onClick={() => void act(start)}>{busy ? "Starting" : "Start"}</button>}
            {state === "RUNNING" && <a className="button" href={`#/workspaces/${name}`}>Open</a>}
            {state !== "STOPPED" && (
              <button className="second" disabled={busy || state === "STOPPING"}
                onClick={() => void act(() => api.stopWorkspace(name).then(onChange))}>Stop</button>
            )}
            {workspace.run && <a href={`#/runs/${workspace.run}`}>Log</a>}
            <button type="button" className="plain" aria-expanded={secrets} onClick={() => setSecrets(!secrets)}>Secrets</button>
            {state === "STOPPED" && (removing
              ? <button className="danger" disabled={busy} onClick={() => void act(() => api.deleteWorkspace(name).then(onChange))}>
                  Delete it and its files
                </button>
              : <button className="plain" onClick={() => setRemoving(true)}>Delete</button>)}
          </>
        )}
      </div>
    </section>
  );
}
