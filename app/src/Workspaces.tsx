import { useState } from "react";
import { api, ApprovalNeeded, type Workspace } from "./api";
import { DEFAULTS, Facts, MachineForm } from "./MachineForm";
import { Secrets } from "./Secrets";
import { ErrorNote, useAction, usePolling } from "./shared";

const NEW = "#/new-workspace";
/** Where to make a workspace from a configuration. */
export const newFrom = (configuration: string) => `${NEW}?from=${configuration}`;

export function Workspaces({ address }: { address: string }) {
  const { value: workspaces, error, reload } = usePolling(api.workspaces, 2000);
  const adding = address.startsWith(NEW);
  return (
    <>
      <div className="title">
        <h1>Workspaces</h1>
        {!adding && <a className="button" href={NEW}>New workspace</a>}
      </div>
      <ErrorNote text={error} />
      {adding && (
        <New from={new URLSearchParams(address.split("?")[1]).get("from") ?? ""}
          onDone={() => { location.hash = "#/workspaces"; reload(); }} />
      )}
      {workspaces?.length === 0 && !adding && (
        <p>A workspace is a machine for one repository, with its tools and AI configuration, that you work in.</p>
      )}
      {workspaces?.map((workspace) => <Card key={workspace.name} workspace={workspace} onChange={reload} />)}
    </>
  );
}

function New({ from, onDone }: { from: string; onDone: () => void }) {
  const { value: configurations, error } = usePolling(api.configurations, 60_000);
  const [chosen, setChosen] = useState(from);
  if (configurations === null) return <ErrorNote text={error} />;
  const configuration = configurations.find((each) => each.name === chosen);
  return (
    <MachineForm key={chosen} name={chosen} before={configuration ?? DEFAULTS} onDone={onDone}
      onSave={(name, settings) => api.createWorkspace({ name, ...settings })}>
      {configurations.length > 0 && (
        <label>
          Configuration
          <select value={configuration ? chosen : ""} onChange={(e) => setChosen(e.target.value)}>
            <option value="">None, I type an address</option>
            {configurations.map(({ name }) => <option key={name}>{name}</option>)}
          </select>
        </label>
      )}
    </MachineForm>
  );
}

function Card({ workspace, onChange }: { workspace: Workspace; onChange: () => void }) {
  const [approval, setApproval] = useState<ApprovalNeeded | null>(null);
  const [removing, setRemoving] = useState(false);
  const [secrets, setSecrets] = useState(false);
  const [editing, setEditing] = useState(false);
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

  if (editing) {
    return (
      <section aria-label={`Settings of ${name}`}>
        <h2>{name}</h2>
        <MachineForm before={workspace} fixedUrl="Stays, because the project folder came from it"
          onDone={() => { setEditing(false); onChange(); }}
          onSave={(_, { url: _url, ...change }) => api.changeWorkspace(name, change)} />
      </section>
    );
  }
  return (
    <section className="card">
      <h2>{name}</h2>
      <p className="facts">
        <Facts of={workspace} />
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
            {state === "STOPPED" && <button className="plain" onClick={() => setEditing(true)}>Edit</button>}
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
