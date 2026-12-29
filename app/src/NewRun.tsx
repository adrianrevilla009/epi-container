import { useState, type FormEvent } from "react";
import { api, ApprovalNeeded, type Project } from "./api";
import { ErrorNote, useAction } from "./shared";

export function NewRun() {
  const [url, setUrl] = useState("");
  const [branch, setBranch] = useState("");
  const [project, setProject] = useState<Project | null>(null);
  const { busy, error, act } = useAction();

  function look(event: FormEvent) {
    event.preventDefault();
    setProject(null);
    void act(async () => setProject(await api.look(url, branch)));
  }

  return (
    <>
      <h1>New run</h1>
      <form className="card" onSubmit={look}>
        <label>
          Git address
          <input type="url" placeholder="https://github.com/you/project" value={url} required
            onChange={(e) => setUrl(e.target.value)} />
        </label>
        <label>
          Branch or tag <small>Leave empty for the default branch</small>
          <input value={branch} onChange={(e) => setBranch(e.target.value)} />
        </label>
        <ErrorNote text={error} />
        <button disabled={busy}>{busy ? "Loading the project" : "Load the project"}</button>
      </form>
      {project?.workflows.length === 0 && (
        <p>This project has no workflows. You can still work in it, as a <a href="#/workspaces">workspace</a>.</p>
      )}
      {project !== null && project.workflows.length > 0 && <Start key={project.url + project.commit} project={project} />}
    </>
  );
}

function Start({ project }: { project: Project }) {
  const [workflow, setWorkflow] = useState(project.workflows[0]);
  const [runner, setRunner] = useState(project.runners[0]);
  const [inputs, setInputs] = useState<Record<string, string>>({});
  const [approval, setApproval] = useState<ApprovalNeeded | null>(null);
  const { busy, error, act } = useAction();

  async function start() {
    const wanted = Object.fromEntries(workflow.inputs.map((name) => [name, inputs[name] ?? ""]));
    try {
      const run = await api.start({ url: project.url, commit: project.commit, workflow: workflow.name, runner, inputs: wanted });
      location.hash = `#/runs/${run.id}`;
    } catch (e) {
      if (!(e instanceof ApprovalNeeded)) throw e;
      setApproval(e);
    }
  }

  async function approveAndStart(requests: string[]) {
    await api.approve({ source: sourceOf(project.url), requests });
    setApproval(null);
    await start();
  }

  if (approval) {
    return (
      <Approval of={approval} busy={busy} error={error} action="Approve and start"
        onApprove={() => void act(() => approveAndStart(approval.requests))} onBack={() => setApproval(null)} />
    );
  }
  return (
    <form className="card" onSubmit={(event) => { event.preventDefault(); void act(start); }}>
      <p>Commit <code>{project.commit.slice(0, 10)}</code></p>
      <label>
        Workflow
        <select value={workflow.name}
          onChange={(e) => setWorkflow(project.workflows.find((each) => each.name === e.target.value)!)}>
          {project.workflows.map(({ name }) => <option key={name}>{name}</option>)}
        </select>
      </label>
      {workflow.inputs.map((name) => (
        <label key={name}>
          {name}
          <input value={inputs[name] ?? ""} onChange={(e) => setInputs({ ...inputs, [name]: e.target.value })} />
        </label>
      ))}
      {project.runners.length > 1 && (
        <label>
          Where
          <select value={runner} onChange={(e) => setRunner(e.target.value)}>
            {project.runners.map((name) => <option key={name}>{name}</option>)}
          </select>
        </label>
      )}
      <ErrorNote text={error} />
      <button disabled={busy}>Start</button>
    </form>
  );
}

/** The name of a project in its approval. */
export const sourceOf = (url: string) => url.replace(/\.git$/, "");

interface ApprovalProps {
  of: ApprovalNeeded;
  busy: boolean;
  error: string | null;
  action: string;
  onApprove: () => void;
  onBack: () => void;
}

export function Approval({ of: { requests, approvedBefore }, busy, error, action, onApprove, onBack }: ApprovalProps) {
  return (
    <section className="card narrow">
      <h2>{approvedBefore.length > 0 ? "This project's requests have changed" : "This project needs your approval"}</h2>
      <p>Its containers could then do the following. Everything else stays blocked.</p>
      <Changes now={requests} before={approvedBefore} />
      <ErrorNote text={error} />
      <div className="actions">
        <button disabled={busy} onClick={onApprove}>{action}</button>
        <button className="second" onClick={onBack}>Back</button>
      </div>
    </section>
  );
}

/** Marks what is different from the last approval. */
function Changes({ now, before }: { now: string[]; before: string[] }) {
  const gone = before.filter((line) => !now.includes(line));
  return (
    <ul className="requests">
      {now.map((line) => {
        const isNew = before.length > 0 && !before.includes(line);
        return <li key={line} className={isNew ? "added" : undefined}>{line}{isNew && <strong> New</strong>}</li>;
      })}
      {gone.map((line) => <li key={line} className="removed"><s>{line}</s> No longer</li>)}
    </ul>
  );
}
