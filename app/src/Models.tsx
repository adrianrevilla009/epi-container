import { useState, type FormEvent } from "react";
import { api, type Model } from "./api";
import { ErrorNote, useAction, usePolling } from "./shared";

/** Models that a person runs themselves, to choose for a workspace or a step. */
export function Models() {
  const { value: models, error, reload } = usePolling(api.models, 10_000);
  const [adding, setAdding] = useState(false);
  return (
    <>
      <div className="title">
        <h1>Models</h1>
        {!adding && models !== null && <button onClick={() => setAdding(true)}>New model</button>}
      </div>
      <p>
        Models that you run yourself, such as Qwen with Ollama. They cost nothing here. Claude needs no entry: it works
        with your <code>ANTHROPIC_API_KEY</code>.
      </p>
      <ErrorNote text={error} />
      {adding && <Form onDone={() => { setAdding(false); reload(); }} />}
      {models?.map((model) => <Card key={model.name} model={model} onChange={reload} />)}
    </>
  );
}

function Form({ before, onDone }: { before?: Model; onDone: () => void }) {
  const [name, setName] = useState(before?.name ?? "");
  const [model, setModel] = useState(before?.model ?? "");
  const [url, setUrl] = useState(before?.url ?? "http://localhost:11434");
  const [context, setContext] = useState(String(before?.context ?? 64_000));
  const { busy, error, act } = useAction();

  function save(event: FormEvent) {
    event.preventDefault();
    void act(async () => {
      await api.saveModel({ name, model, url, context: Number(context) });
      onDone();
    });
  }

  return (
    <form className="card" onSubmit={save}>
      {!before && (
        <label>
          Name <small>How you want to call it</small>
          <input value={name} placeholder="qwen" pattern="[a-z0-9][a-z0-9._\-]{0,39}" required onChange={(e) => setName(e.target.value)} />
        </label>
      )}
      <label>
        Model <small>As <code>ollama list</code> shows it</small>
        <input value={model} placeholder="qwen3-coder:30b" required onChange={(e) => setModel(e.target.value)} />
      </label>
      <label>
        Server's address <small>This is Ollama on your computer</small>
        <input type="url" value={url} required onChange={(e) => setUrl(e.target.value)} />
      </label>
      <label>
        Context in tokens <small>As the server is set up. 64000 or more for coding</small>
        <input type="number" min={1000} max={10_000_000} value={context} required onChange={(e) => setContext(e.target.value)} />
      </label>
      <ErrorNote text={error} />
      <div className="actions">
        <button disabled={busy}>Save</button>
        <button type="button" className="second" onClick={onDone}>Back</button>
      </div>
    </form>
  );
}

function Card({ model, onChange }: { model: Model; onChange: () => void }) {
  const [editing, setEditing] = useState(false);
  const [answer, setAnswer] = useState<string | null>(null);
  const testing = useAction();
  const { busy, error, act } = useAction();
  if (editing) {
    return (
      <section aria-label={`Settings of ${model.name}`}>
        <h2>{model.name}</h2>
        <Form before={model} onDone={() => { setEditing(false); onChange(); }} />
      </section>
    );
  }

  async function test() {
    setAnswer(null);
    const { text, milliseconds } = await api.testModel(model.name);
    setAnswer(`It answered after ${(milliseconds / 1000).toFixed(1)} seconds: ${text}`);
  }

  return (
    <section className="card">
      <h2>{model.name}</h2>
      <p className="facts">
        <span>{model.model}</span><span>{model.url}</span><span>{model.context.toLocaleString("en-US")} tokens</span>
      </p>
      {answer && <p role="status">{answer}</p>}
      <ErrorNote text={testing.error ?? error} />
      <div className="actions">
        <button disabled={testing.busy} onClick={() => void testing.act(test)}>
          {testing.busy ? "Waiting for its answer" : "Test"}
        </button>
        <button className="second" onClick={() => setEditing(true)}>Edit</button>
        <button className="plain" disabled={busy} onClick={() => void act(() => api.deleteModel(model.name).then(onChange))}>Remove</button>
      </div>
    </section>
  );
}
