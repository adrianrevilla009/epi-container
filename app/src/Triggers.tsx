import { useState, type FormEvent } from "react";
import { api, ApprovalNeeded, type Project, type Trigger, type TriggerEvent, type TriggerItem, type TriggerSettings } from "./api";
import { Approval, sourceOf } from "./NewRun";
import { dateTime, ErrorNote, Status, useAction, usePolling } from "./shared";

const EVENTS: Record<TriggerEvent, string> = {
  SCHEDULE: "At a time",
  ISSUE: "For each new issue on GitHub",
  PULL_REQUEST: "For each new pull request on GitHub, and each new commit in one",
};

const NEW: TriggerSettings = {
  event: "SCHEDULE", url: "", branch: "", workflow: "", runner: "", inputs: {}, schedule: "0 9 * * 1-5", zone: "", label: "",
};

/** What starts workflows without a person. */
export function Triggers() {
  const { value: triggers, error, reload } = usePolling(api.triggers, 5000);
  const [adding, setAdding] = useState(false);
  return (
    <>
      <div className="title">
        <h1>Triggers</h1>
        {!adding && triggers !== null && <button onClick={() => setAdding(true)}>New trigger</button>}
      </div>
      <p>
        They start a workflow at a time, or for a new issue or pull request, as long as Epi is running. Issues and pull
        requests only count if their author belongs to the repository.
      </p>
      <ErrorNote text={error} />
      {adding && <Form taken={triggers?.map(({ name }) => name) ?? []} onDone={() => { setAdding(false); reload(); }} />}
      {triggers?.map((trigger) => <Card key={trigger.name} trigger={trigger} onChange={reload} />)}
    </>
  );
}

/** Without a trigger to change, it makes a new one, with a name that is not taken. */
function Form({ before, taken = [], onDone }: { before?: Trigger; taken?: string[]; onDone: () => void }) {
  const start = before ?? NEW;
  const [name, setName] = useState(before?.name ?? "");
  const [url, setUrl] = useState(start.url);
  const [branch, setBranch] = useState(start.branch);
  const [event, setEvent] = useState(start.event);
  const [schedule, setSchedule] = useState(start.schedule || NEW.schedule);
  const [zone, setZone] = useState(start.zone || Intl.DateTimeFormat().resolvedOptions().timeZone);
  const [label, setLabel] = useState(start.label);
  const [project, setProject] = useState<Project | null>(null);
  const [workflow, setWorkflow] = useState(start.workflow);
  const [runner, setRunner] = useState(start.runner);
  const [inputs, setInputs] = useState(start.inputs);
  const [approval, setApproval] = useState<ApprovalNeeded | null>(null);
  const { busy, error, act } = useAction();
  const chosen = project?.workflows.find((each) => each.name === workflow) ?? project?.workflows[0];
  const where = project?.runners.includes(runner) ? runner : project?.runners[0];

  async function save() {
    if (!project || !chosen || !where) {
      setProject(await api.look(url, branch));
      return;
    }
    if (taken.includes(name)) throw new Error(`There is a trigger '${name}' already`);
    const timed = event === "SCHEDULE";
    try {
      await api.saveTrigger(name, {
        event, url: project.url, branch, workflow: chosen.name, runner: where,
        inputs: Object.fromEntries(chosen.inputs.map((each) => [each, inputs[each] ?? ""])),
        schedule: timed ? schedule : "", zone: timed ? zone : "", label: timed ? "" : label,
      });
      onDone();
    } catch (e) {
      if (!(e instanceof ApprovalNeeded)) throw e;
      setApproval(e);
    }
  }

  async function approveAndSave({ requests }: ApprovalNeeded) {
    await api.approve({ source: sourceOf(project!.url), requests });
    setApproval(null);
    await save();
  }

  if (approval) {
    return (
      <Approval of={approval} busy={busy} error={error} action="Approve and save"
        onApprove={() => void act(() => approveAndSave(approval))} onBack={() => setApproval(null)} />
    );
  }
  return (
    <form className="card" onSubmit={(e: FormEvent) => { e.preventDefault(); void act(save); }}>
      {!before && (
        <label>
          Name <small>Small letters, digits and "-"</small>
          <input value={name} pattern="[a-z0-9][a-z0-9\-]{0,39}" required onChange={(e) => setName(e.target.value)} />
        </label>
      )}
      <label>
        Starts
        <select value={event} onChange={(e) => setEvent(e.target.value as TriggerEvent)}>
          {Object.entries(EVENTS).map(([value, text]) => <option key={value} value={value}>{text}</option>)}
        </select>
      </label>
      {event === "SCHEDULE" ? (
        <>
          <label>
            Schedule <small>Minute, hour, day, month, weekday. "0 9 * * 1-5" is 9:00 from Monday to Friday</small>
            <input value={schedule} required onChange={(e) => setSchedule(e.target.value)} />
          </label>
          <label>
            Time zone
            <input value={zone} required onChange={(e) => setZone(e.target.value)} />
          </label>
        </>
      ) : (
        <label>
          Label <small>Leave empty for all</small>
          <input value={label} onChange={(e) => setLabel(e.target.value)} />
        </label>
      )}
      <label>
        Git address
        <input type="url" placeholder="https://github.com/you/project" value={url} required
          onChange={(e) => { setUrl(e.target.value); setProject(null); }} />
      </label>
      <label>
        Branch <small>{event === "PULL_REQUEST" ? "Only pull requests into it. Leave empty for all" : "Leave empty for the default branch"}</small>
        <input value={branch} onChange={(e) => { setBranch(e.target.value); setProject(null); }} />
      </label>
      {chosen && (
        <label>
          Workflow
          <select value={chosen.name} onChange={(e) => setWorkflow(e.target.value)}>
            {project!.workflows.map((each) => <option key={each.name}>{each.name}</option>)}
          </select>
        </label>
      )}
      {chosen?.inputs.map((each) => (
        <label key={each}>
          {each} {event !== "SCHEDULE" && <small>Text, or for example {"{number}"}, {"{title}"} or {"{body}"}</small>}
          <input value={inputs[each] ?? ""} onChange={(e) => setInputs({ ...inputs, [each]: e.target.value })} />
        </label>
      ))}
      {project && project.runners.length > 1 && (
        <label>
          Where
          <select value={where} onChange={(e) => setRunner(e.target.value)}>
            {project.runners.map((each) => <option key={each}>{each}</option>)}
          </select>
        </label>
      )}
      {project && !chosen && <p>This project has no workflows, so there is nothing to start.</p>}
      <ErrorNote text={error} />
      <div className="actions">
        <button disabled={busy || (project !== null && !chosen)}>{project ? "Save" : busy ? "Loading the project" : "Load the project"}</button>
        <button type="button" className="second" onClick={onDone}>Back</button>
      </div>
    </form>
  );
}

function Card({ trigger, onChange }: { trigger: Trigger; onChange: () => void }) {
  const { name, event, paused } = trigger;
  const [editing, setEditing] = useState(false);
  const [removing, setRemoving] = useState(false);
  const [number, setNumber] = useState("");
  const [approval, setApproval] = useState<ApprovalNeeded | null>(null);
  const { busy, error, act } = useAction();
  if (editing) {
    return (
      <section aria-label={`Settings of ${name}`}>
        <h2>{name}</h2>
        <Form before={trigger} onDone={() => { setEditing(false); onChange(); }} />
      </section>
    );
  }

  async function start() {
    try {
      const run = await api.startTrigger(name, event === "SCHEDULE" ? null : Number(number));
      location.hash = `#/runs/${run.id}`;
    } catch (e) {
      if (!(e instanceof ApprovalNeeded)) throw e;
      setApproval(e);
    }
  }

  async function approveAndStart({ requests }: ApprovalNeeded) {
    await api.approve({ source: sourceOf(trigger.url), requests });
    setApproval(null);
    await start();
  }

  if (approval) {
    return (
      <Approval of={approval} busy={busy} error={error} action="Approve and start"
        onApprove={() => void act(() => approveAndStart(approval))} onBack={() => setApproval(null)} />
    );
  }

  return (
    <section className="card">
      <h2>{name}</h2>
      <p className="facts">
        <span>{EVENTS[event]}{event === "SCHEDULE" && `: ${trigger.schedule} (${trigger.zone})`}{trigger.label && `, with ${trigger.label}`}</span>
        <span>{trigger.workflow}</span>
        <span>{trigger.url}{trigger.branch && ` (${trigger.branch})`}</span>
        <span>{trigger.runner}</span>
        {paused ? <span>Paused</span> : event === "SCHEDULE" && <span>Next: {dateTime(trigger.nextAt)}</span>}
      </p>
      <ErrorNote text={trigger.problem} />
      {trigger.newest.length > 0 && (
        <ul className="requests" aria-label={`Started by ${name}`}>
          {trigger.newest.map((item) => <Started key={item.item} item={item} event={event} />)}
        </ul>
      )}
      <ErrorNote text={error} />
      <form className="actions" onSubmit={(e: FormEvent) => { e.preventDefault(); void act(start); }}>
        {event !== "SCHEDULE" && (
          <label className="inline">
            Number <input type="number" min={1} value={number} required onChange={(e) => setNumber(e.target.value)} />
          </label>
        )}
        <button disabled={busy}>Start now</button>
        <button type="button" className="second" disabled={busy}
          onClick={() => void act(() => api.actOnTrigger(name, paused ? "resume" : "pause").then(onChange))}>
          {paused ? "Resume" : "Pause"}
        </button>
        <button type="button" className="second" onClick={() => setEditing(true)}>Edit</button>
        {removing
          ? <button type="button" className="danger" disabled={busy} onClick={() => void act(() => api.deleteTrigger(name).then(onChange))}>Delete it</button>
          : <button type="button" className="plain" onClick={() => setRemoving(true)}>Delete</button>}
      </form>
    </section>
  );
}

function Started({ item, event }: { item: TriggerItem; event: TriggerEvent }) {
  const [number, commit] = item.item.split("@");
  const what = event === "SCHEDULE" ? dateTime(item.at) : `Number ${number}${commit ? ` at ${commit.slice(0, 10)}` : ""}, ${dateTime(item.at)}`;
  return (
    <li>
      {item.runId && item.runState
        ? <><a href={`#/runs/${item.runId}`}>{what}</a> <Status run={{ state: item.runState, outcome: item.outcome }} /></>
        : <>{what}: {item.state === "SKIPPED" ? "not started. " : item.state === "FAILED" ? "could not start. " : "starting"}{item.note}</>}
    </li>
  );
}
