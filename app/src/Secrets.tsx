import { useState, type FormEvent } from "react";
import { api } from "./api";
import { ErrorNote, useAction, usePolling } from "./shared";

/** The page for the secrets that everything may ask for. */
export function SharedSecrets() {
  return (
    <>
      <h1>Secrets</h1>
      <p>For all workspaces and runs. A workspace can have its own instead, under <a href="#/workspaces">Workspaces</a>.</p>
      <div className="card"><Secrets /></div>
    </>
  );
}

/** A workspace's own secrets, or those for all. A value can be entered and removed, but is never shown again. */
export function Secrets({ workspace }: { workspace?: string }) {
  const { value: secrets, error: loadError, reload } = usePolling(() => api.secrets(workspace), 60_000);
  const [name, setName] = useState("");
  const [value, setValue] = useState("");
  const { busy, error, act } = useAction();

  function save(event: FormEvent) {
    event.preventDefault();
    void act(async () => {
      await api.putSecret(workspace, name, value);
      setName("");
      setValue("");
      reload();
    });
  }

  return (
    <form className="secrets" onSubmit={save}>
      <p><small>
        Kept encrypted. A machine gets one only if its repository asks for it in <code>.epi/epi.yaml</code> and
        you approve, and then as a placeholder. <code>ANTHROPIC_API_KEY</code> is for <code>ai: true</code>.
      </small></p>
      <ErrorNote text={loadError ?? error} />
      <ul aria-label={`Secrets of ${workspace ?? "all"}`}>
        {secrets?.map((secret) => (
          <li key={secret.name}>
            <code>{secret.name}</code>{" "}
            <button type="button" className="plain" disabled={busy}
              onClick={() => void act(() => api.deleteSecret(workspace, secret.name).then(reload))}>Remove</button>
          </li>
        ))}
      </ul>
      <label>
        Secret's name
        <input value={name} pattern="[A-Z_][A-Z0-9_]{0,99}" placeholder="CONFLUENCE_TOKEN" required
          onChange={(e) => setName(e.target.value)} />
      </label>
      <label>
        Value
        <input type="password" autoComplete="off" value={value} required onChange={(e) => setValue(e.target.value)} />
      </label>
      <button className="second" disabled={busy}>Save secret</button>
    </form>
  );
}
