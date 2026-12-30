import { useState, type FormEvent, type ReactNode } from "react";
import { api, type MachineSettings } from "./api";
import { SkillPicker } from "./SkillPicker";
import { isOffered, ToolPicker } from "./ToolPicker";
import { duration, ErrorNote, useAction, usePolling } from "./shared";

export const DEFAULTS: MachineSettings = { url: "", branch: "", runner: "", idleSeconds: 30 * 60, root: false, model: "", skills: [], tools: [] };

interface Props {
  before: MachineSettings;
  /** Left out where the name can't change. */
  name?: string;
  /** Why the address can't change. */
  fixedUrl?: string;
  children?: ReactNode;
  /** Shown after the other settings. */
  more?: ReactNode;
  onSave: (name: string, settings: MachineSettings) => Promise<unknown>;
  onDone: () => void;
}

/** What a person decides about a machine: for a configuration, and for a new or an existing workspace. */
export function MachineForm({ before, name: nameBefore, fixedUrl, children, more, onSave, onDone }: Props) {
  const { value: runners } = usePolling(api.runners, 60_000);
  const [name, setName] = useState(nameBefore ?? "");
  const [url, setUrl] = useState(before.url);
  const [branch, setBranch] = useState(before.branch);
  const [chosen, setRunner] = useState(before.runner);
  const runner = chosen || (runners?.includes("local") === false ? runners[0] : "local");
  const [idle, setIdle] = useState(String(before.idleSeconds / 60));
  const { value: models } = usePolling(api.models, 60_000);
  const { value: claude } = usePolling(api.claudeModels, 60_000);
  const [model, setModel] = useState(before.model);
  const [root, setRoot] = useState(before.root);
  const { value: offeredTools } = usePolling(api.tools, 3_600_000);
  const [chosenTools, setTools] = useState(before.tools);
  const { value: offered } = usePolling(api.skills, 3_600_000);
  const [chosenSkills, setSkills] = useState(before.skills);
  // Another version of Epi can have fewer than the one that saved this.
  const skills = offered ? chosenSkills.filter((each) => offered.some(({ name }) => name === each)) : chosenSkills;
  const tools = offeredTools ? chosenTools.filter((each) => isOffered(offeredTools, each)) : chosenTools;
  const { busy, error, act } = useAction();

  function save(event: FormEvent) {
    event.preventDefault();
    void act(async () => {
      await onSave(name, { url, branch, runner, idleSeconds: Math.round(Number(idle) * 60), root, model, skills, tools });
      onDone();
    });
  }

  return (
    <form className="card" onSubmit={save}>
      {children}
      {nameBefore !== undefined && (
        <label>
          Name <small>Small letters, digits and "-"</small>
          <input value={name} pattern="[a-z0-9][a-z0-9\-]{0,39}" required onChange={(e) => setName(e.target.value)} />
        </label>
      )}
      <label>
        Git address {fixedUrl && <small>{fixedUrl}</small>}
        <input type="url" placeholder="https://github.com/you/project" value={url} required disabled={fixedUrl !== undefined}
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
        <input type="number" min={0.17} step="any" max={10080} value={idle} required onChange={(e) => setIdle(e.target.value)} />
      </label>
      <label>
        AI model <small>Leave empty for the AI program's default</small>
        <input value={model} list="models" onChange={(e) => setModel(e.target.value)} />
        <datalist id="models">
          {models?.map(({ name }) => <option key={name} value={name}>Your own</option>)}
          {claude?.map((name) => <option key={name} value={name} />)}
        </datalist>
        {models?.some(({ name }) => name === model) && <small>Only your own models can be used in it then. Nothing goes to Anthropic.</small>}
      </label>
      <label className="check">
        <input type="checkbox" checked={root} onChange={(e) => setRoot(e.target.checked)} />
        Root and Docker
        <small>What runs in the machine can then take control of the computer it is on. Only for repositories you trust.</small>
      </label>
      {offeredTools && <ToolPicker offered={offeredTools} ticked={tools} onChange={setTools} />}
      {offered && <SkillPicker offered={offered} ticked={skills} onChange={setSkills} />}
      {more}
      <ErrorNote text={error} />
      <div className="actions">
        <button disabled={busy}>Save</button>
        <button type="button" className="second" onClick={onDone}>Back</button>
      </div>
    </form>
  );
}

/** The settings in a line of facts. */
export function Facts({ of: { url, branch, runner, idleSeconds, root, model, skills, tools } }: { of: MachineSettings }) {
  return (
    <>
      <span>{url}{branch && ` (${branch})`}</span>
      <span>{runner}</span>
      {root && <span>Root and Docker</span>}
      {model && <span>{model}</span>}
      {tools.length > 0 && <span>{tools.join(", ")}</span>}
      {skills.length > 0 && <span title={skills.join(", ")}>{skills.length} {skills.length === 1 ? "skill" : "skills"}</span>}
      <span>Stops after {duration(idleSeconds)} without use</span>
    </>
  );
}
