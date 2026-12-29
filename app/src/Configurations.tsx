import { useState } from "react";
import { api, ApprovalNeeded, type Configuration, type MachineSettings, type Prebuild } from "./api";
import { Check } from "./Check";
import { DEFAULTS, Facts, MachineForm } from "./MachineForm";
import { Approval, sourceOf } from "./NewRun";
import { dateTime, ErrorNote, useAction, usePolling } from "./shared";
import { newFrom } from "./Workspaces";

/** Repositories that are saved once and then chosen for new workspaces. */
export function Configurations() {
  const { value: configurations, error, reload } = usePolling(api.configurations, 5000);
  const [adding, setAdding] = useState(false);
  return (
    <>
      <div className="title">
        <h1>Configurations</h1>
        {!adding && configurations !== null && <button onClick={() => setAdding(true)}>New configuration</button>}
      </div>
      <ErrorNote text={error} />
      <p>Repositories that describe a machine, to choose from for a new workspace. Changing one here does not change workspaces that exist.</p>
      {adding && <Form taken={configurations?.map(({ name }) => name) ?? []} onDone={() => { setAdding(false); reload(); }} />}
      {configurations?.map((each) => <Card key={each.name} configuration={each} onChange={reload} />)}
    </>
  );
}

/** Without a configuration to change, it makes a new one, with a name that is not taken. */
function Form({ before, taken = [], onDone }: { before?: Configuration; taken?: string[]; onDone: () => void }) {
  const [typed, setTyped] = useState<{ name: string; settings: MachineSettings }>({ name: before?.name ?? "", settings: before ?? DEFAULTS });
  const [prebuild, setPrebuild] = useState(before?.prebuild ?? false);
  const [approval, setApproval] = useState<ApprovalNeeded | null>(null);
  const { busy, error, act } = useAction();

  async function save(newName: string, settings: MachineSettings) {
    const name = before?.name ?? newName;
    if (taken.includes(name)) throw new Error(`There is a configuration '${name}' already`);
    try {
      await api.saveConfiguration(name, { ...settings, prebuild });
    } catch (e) {
      if (e instanceof ApprovalNeeded) {
        setTyped({ name, settings });
        setApproval(e);
      }
      throw e;
    }
  }

  async function approveAndSave({ requests }: ApprovalNeeded) {
    await api.approve({ source: sourceOf(typed.settings.url), requests });
    await save(typed.name, typed.settings);
    onDone();
  }

  if (approval) {
    return (
      <Approval of={approval} busy={busy} error={error} action="Approve and save"
        onApprove={() => void act(() => approveAndSave(approval))} onBack={() => setApproval(null)} />
    );
  }
  return (
    <MachineForm name={before ? undefined : typed.name} before={typed.settings} onSave={save} onDone={onDone}
      more={(
        <label className="check">
          <input type="checkbox" checked={prebuild} onChange={(e) => setPrebuild(e.target.checked)} />
          Prebuilt workspaces
          <small>Clones the project and carries out its hooks ahead of time, again for each new commit and once a day. New workspaces then start sooner.</small>
        </label>
      )} />
  );
}

function Card({ configuration, onChange }: { configuration: Configuration; onChange: () => void }) {
  const { name } = configuration;
  const [editing, setEditing] = useState(false);
  const [removing, setRemoving] = useState(false);
  const [approval, setApproval] = useState<ApprovalNeeded | null>(null);
  const { busy, error, act } = useAction();
  if (editing) {
    return (
      <section aria-label={`Settings of ${name}`}>
        <h2>{name}</h2>
        <Form before={configuration} onDone={() => { setEditing(false); onChange(); }} />
      </section>
    );
  }

  async function prebuild() {
    try {
      await api.prebuild(name);
      onChange();
    } catch (e) {
      if (!(e instanceof ApprovalNeeded)) throw e;
      setApproval(e);
    }
  }

  async function approveAndPrebuild({ requests }: ApprovalNeeded) {
    await api.approve({ source: sourceOf(configuration.url), requests });
    setApproval(null);
    await prebuild();
  }

  if (approval) {
    return (
      <Approval of={approval} busy={busy} error={error} action="Approve and prebuild"
        onApprove={() => void act(() => approveAndPrebuild(approval))} onBack={() => setApproval(null)} />
    );
  }
  return (
    <section className="card">
      <h2>{name}</h2>
      <p className="facts"><Facts of={configuration} /></p>
      {configuration.prebuild && <Prebuilds of={configuration.prebuilds} />}
      <ErrorNote text={error} />
      <div className="actions">
        <a className="button" href={newFrom(name)}>New workspace</a>
        <button className="second" onClick={() => setEditing(true)}>Edit</button>
        {configuration.prebuild && configuration.prebuilds[0]?.state !== "BUILDING" && (
          <button className="second" disabled={busy} onClick={() => void act(prebuild)}>Prebuild now</button>
        )}
        {removing
          ? <button className="danger" disabled={busy} onClick={() => void act(() => api.deleteConfiguration(name).then(onChange))}>Delete it</button>
          : <button className="plain" onClick={() => setRemoving(true)}>Delete</button>}
        <Check settings={configuration} />
      </div>
    </section>
  );
}

const STATES: Record<Prebuild["state"], [string, string]> = {
  READY: ["Ready", "good"],
  BUILDING: ["Being prebuilt", "active"],
  FAILED: ["Could not be prebuilt", "bad"],
  EXPIRED: ["Too old to be used", "quiet"],
};

/** What is ready for new workspaces, and what is on its way. */
function Prebuilds({ of: prebuilds }: { of: Prebuild[] }) {
  return (
    <>
      <h3>Prebuilt workspaces</h3>
      {prebuilds.length === 0 && <p>The first one starts in a moment</p>}
      <ul className="requests" aria-label="Prebuilt workspaces">
        {prebuilds.map(({ id, state, gitCommit, at, runId, problem }) => {
          const [text, tone] = STATES[state];
          return (
            <li key={id}>
              <span className={`status ${tone}`}>{text}</span>{" "}
              {gitCommit && `Commit ${gitCommit.slice(0, 10)}, `}{dateTime(at)}{" "}
              {runId && <a href={`#/runs/${runId}`}>Log</a>}
              <ErrorNote text={problem} />
            </li>
          );
        })}
      </ul>
    </>
  );
}
