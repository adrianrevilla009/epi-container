import { useState } from "react";
import { api, type Configuration } from "./api";
import { Check } from "./Check";
import { DEFAULTS, Facts, MachineForm } from "./MachineForm";
import { ErrorNote, useAction, usePolling } from "./shared";
import { newFrom } from "./Workspaces";

/** Repositories that are saved once and then chosen for new workspaces. */
export function Configurations() {
  const { value: configurations, error, reload } = usePolling(api.configurations, 10_000);
  const [adding, setAdding] = useState(false);

  async function add(name: string, settings: typeof DEFAULTS) {
    if (configurations?.some((each) => each.name === name)) throw new Error(`There is a configuration '${name}' already`);
    await api.saveConfiguration(name, settings);
  }

  return (
    <>
      <div className="title">
        <h1>Configurations</h1>
        {!adding && configurations !== null && <button onClick={() => setAdding(true)}>New configuration</button>}
      </div>
      <ErrorNote text={error} />
      <p>Repositories that describe a machine, to choose from for a new workspace. Changing one here does not change workspaces that exist.</p>
      {adding && <MachineForm name="" before={DEFAULTS} onSave={add} onDone={() => { setAdding(false); reload(); }} />}
      {configurations?.map((each) => <Card key={each.name} configuration={each} onChange={reload} />)}
    </>
  );
}

function Card({ configuration, onChange }: { configuration: Configuration; onChange: () => void }) {
  const { name } = configuration;
  const [editing, setEditing] = useState(false);
  const [removing, setRemoving] = useState(false);
  const { busy, error, act } = useAction();
  if (editing) {
    return (
      <section aria-label={`Settings of ${name}`}>
        <h2>{name}</h2>
        <MachineForm before={configuration} onSave={(_, settings) => api.saveConfiguration(name, settings)}
          onDone={() => { setEditing(false); onChange(); }} />
      </section>
    );
  }
  return (
    <section className="card">
      <h2>{name}</h2>
      <p className="facts"><Facts of={configuration} /></p>
      <ErrorNote text={error} />
      <div className="actions">
        <a className="button" href={newFrom(name)}>New workspace</a>
        <button className="second" onClick={() => setEditing(true)}>Edit</button>
        {removing
          ? <button className="danger" disabled={busy} onClick={() => void act(() => api.deleteConfiguration(name).then(onChange))}>Delete it</button>
          : <button className="plain" onClick={() => setRemoving(true)}>Delete</button>}
        <Check settings={configuration} />
      </div>
    </section>
  );
}
