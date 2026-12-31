import { useState, type FormEvent } from "react";
import { api, type SkillChange, type SkillSource } from "./api";
import { Diff } from "./Diff";
import { dateTime, ErrorNote, useAction, usePolling } from "./shared";

/** A person's own repositories, whose skills can be ticked beside the public ones. */
export function Skills() {
  const { value: sources, error, reload } = usePolling(api.skillSources, 10_000);
  const [adding, setAdding] = useState(false);
  return (
    <>
      <div className="title">
        <h1>Skills</h1>
        {!adding && sources !== null && <button onClick={() => setAdding(true)}>New source</button>}
      </div>
      <p>
        Your own git repositories with skills. Each folder with a <code>SKILL.md</code> can then be ticked under "Skills for
        the AI" in a configuration or workspace, beside the public ones that Epi brings.
      </p>
      <ErrorNote text={error} />
      {adding && <Form taken={sources?.map(({ name }) => name) ?? []} onDone={() => { setAdding(false); reload(); }} />}
      {sources?.map((source) => <Card key={source.name} source={source} onChange={reload} />)}
    </>
  );
}

function Form({ before, taken = [], onDone }: { before?: SkillSource; taken?: string[]; onDone: () => void }) {
  const [name, setName] = useState(before?.name ?? "");
  const [url, setUrl] = useState(before?.url ?? "");
  const [branch, setBranch] = useState(before?.branch ?? "");
  const { busy, error, act } = useAction();

  function save(event: FormEvent) {
    event.preventDefault();
    void act(async () => {
      if (taken.includes(name)) throw new Error(`There is a source '${name}' already`);
      await api.saveSkillSource(name, { url, branch });
      onDone();
    });
  }

  return (
    <form className="card" onSubmit={save}>
      {!before && (
        <label>
          Name <small>Goes before the name of each skill, as in team:code-style</small>
          <input value={name} placeholder="team" pattern="[a-z0-9][a-z0-9\-]{0,39}" required onChange={(e) => setName(e.target.value)} />
        </label>
      )}
      <label>
        Git address <small>A private one needs its token under Secrets, such as GIT_TOKEN_GITHUB_COM</small>
        <input type="url" placeholder="https://github.com/you/skills" value={url} required onChange={(e) => setUrl(e.target.value)} />
      </label>
      <label>
        Branch or tag <small>Leave empty for the default branch</small>
        <input value={branch} onChange={(e) => setBranch(e.target.value)} />
      </label>
      <ErrorNote text={error} />
      <div className="actions">
        <button disabled={busy}>{busy ? "Reading its skills" : "Save"}</button>
        <button type="button" className="second" onClick={onDone}>Back</button>
      </div>
    </form>
  );
}

const KINDS = { ADDED: "new", CHANGED: "changed", REMOVED: "removed" };

function Card({ source, onChange }: { source: SkillSource; onChange: () => void }) {
  const { name, url, branch, gitCommit, updatedAt, skills, leftOut, gone, news, newsProblem } = source;
  const [editing, setEditing] = useState(false);
  const [removing, setRemoving] = useState(false);
  const [result, setResult] = useState<string | null>(null);
  const [read, setRead] = useState<{ commit: string; changes: SkillChange[] } | null>(null);
  const { busy, error, act } = useAction();
  if (editing) {
    return (
      <section aria-label={`Settings of ${name}`}>
        <h2>{name}</h2>
        <Form before={source} onDone={() => { setEditing(false); setResult(null); setRead(null); onChange(); }} />
      </section>
    );
  }

  async function look() {
    setResult(null);
    setRead(null);
    if (!(await api.lookAtSkillSource(name)).news) setResult("Its skills are the newest");
    onChange();
  }

  async function takeOver(commit: string) {
    await api.updateSkillSource(name, commit);
    setRead(null);
    setResult("Taken over. Workspaces get it at their next start");
    onChange();
  }

  return (
    <section className="card" aria-label={name}>
      <h2>{name}</h2>
      <p className="facts">
        <span>{url}{branch && ` (${branch})`}</span>
        <span>{skills.length} {skills.length === 1 ? "skill" : "skills"}</span>
        <span>Commit {gitCommit.slice(0, 10)}, copied {dateTime(updatedAt)}</span>
      </p>
      <details className="picker">
        <summary>Its skills</summary>
        <ul>{skills.map((skill) => <li key={skill}>{skill}</li>)}</ul>
      </details>
      {leftOut.length > 0 && (
        <details className="picker">
          <summary>Left out <small>{leftOut.length}</small></summary>
          <ul>{leftOut.map(({ path, reason }) => <li key={path}>{path}: {reason}</li>)}</ul>
        </details>
      )}
      {gone.length > 0 && (
        <p className="error" role="alert">
          No longer in the source, but still ticked: {gone.join(", ")}. What has it ticked does not start until you edit and save it.
        </p>
      )}
      {news && (
        <p className="attention" role="status">
          {news.changed.length} {news.changed.length === 1 ? "skill" : "skills"} changed in the repository since then
        </p>
      )}
      {read && (
        <ul className="changes" aria-label={`Changes in ${name}`}>
          {read.changes.map(({ name: skill, kind, reason, diff }) => (
            <li key={skill}>
              <details>
                <summary>{skill} <small>{KINDS[kind]}{reason && `: ${reason}`}</small></summary>
                <Diff text={diff} />
              </details>
            </li>
          ))}
        </ul>
      )}
      {newsProblem && <ErrorNote text={`Epi could not look for changes: ${newsProblem}`} />}
      {result && <p role="status">{result}</p>}
      <ErrorNote text={error} />
      <div className="actions">
        {read
          ? <button disabled={busy} onClick={() => void act(() => takeOver(read.commit))}>Take over these changes</button>
          : news && <button disabled={busy} onClick={() => void act(async () => setRead(await api.skillNews(name)))}>Show the changes</button>}
        <button className="second" disabled={busy} onClick={() => void act(look)}>Look for changes</button>
        <button className="second" onClick={() => setEditing(true)}>Edit</button>
        {removing
          ? <button className="danger" disabled={busy} onClick={() => void act(() => api.deleteSkillSource(name).then(onChange))}>Remove it</button>
          : <button className="plain" onClick={() => setRemoving(true)}>Remove</button>}
      </div>
    </section>
  );
}
