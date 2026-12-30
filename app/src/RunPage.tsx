import { useEffect, useLayoutEffect, useRef, useState } from "react";
import { api, type AuditEntry, type LogEntry, type Run } from "./api";
import { Machine } from "./Machine";
import { dateTime, duration, ErrorNote, isOver, isWaiting, readable, Status, useAction, usePolling } from "./shared";

export function RunPage({ id }: { id: string }) {
  const { value: run, error, reload } = usePolling(() => api.run(id), 1000, isOver);
  if (run === null) {
    return <ErrorNote text={error} />;
  }
  return (
    <>
      <div className="title">
        <div>
          <h1>{run.project}: {run.workflow}</h1>
          <p className="facts">
            <Status run={run} />
            <span>Started {dateTime(run.createdAt)}</span>
            {run.finishedAt && <span>Took {duration((Date.parse(run.finishedAt) - Date.parse(run.createdAt)) / 1000)}</span>}
            <span>On {run.runner}</span>
            {run.cause && <span>By the {run.cause}</span>}
          </p>
        </div>
        {!isOver(run) && <Controls run={run} onChange={reload} />}
      </div>
      <ErrorNote text={error} />
      {run.reason && <p className="error">{run.reason}</p>}
      {isWaiting(run) && <Waiting run={run} onChange={reload} />}
      {isOver(run) && <Kept run={run} onChange={reload} />}
      <Log id={id} over={isOver(run)} />
      <Machine kind="runs" id={id} over={isOver(run)} />
      <Audit id={id} over={isOver(run)} />
    </>
  );
}

function Controls({ run, onChange }: { run: Run; onChange: () => void }) {
  const { busy, error, act } = useAction();
  const [pausing, setPausing] = useState(false);
  const [sure, setSure] = useState(false);
  return (
    <div>
      <div className="actions">
        {!isWaiting(run) && (
          <button className="second" disabled={busy || pausing || run.state === "COLLECTING"}
            onClick={() => void act(async () => { await api.act(run.id, "pause"); setPausing(true); })}>
            {pausing ? "Pauses after this step" : "Pause"}
          </button>
        )}
        {sure ? (
          <button className="danger" disabled={busy}
            onClick={() => void act(async () => { await api.act(run.id, "cancel"); onChange(); })}>
            Destroy it and lose its work
          </button>
        ) : (
          <button className="second" onClick={() => setSure(true)}>Destroy</button>
        )}
      </div>
      <ErrorNote text={error} />
    </div>
  );
}

function Waiting({ run, onChange }: { run: Run; onChange: () => void }) {
  const { busy, error, act } = useAction();
  const [patch, setPatch] = useState<string | null>(null);

  useEffect(() => {
    void act(async () => setPatch((await (await api.kept(run.id, "patch"))?.text()) ?? null));
  }, [run.id, act]);

  return (
    <section className="card attention">
      <h2>{run.waitingFor}</h2>
      <p>
        {run.state === "SAVED"
          ? "The container is gone, but the project's files are saved. The run continues in a new container."
          : "The container is paused."}
      </p>
      <ErrorNote text={error} />
      <button disabled={busy} onClick={() => void act(async () => { await api.act(run.id, "resume"); onChange(); })}>
        Continue
      </button>
      {patch && <><h3>Changes so far</h3><Diff text={patch} /></>}
    </section>
  );
}

/** What is left of a run: its changes and its files. */
function Kept({ run, onChange }: { run: Run; onChange: () => void }) {
  const [patch, setPatch] = useState<string | null>(null);
  const [files, setFiles] = useState<Blob | null>(null);
  const [pushed, setPushed] = useState(run.pushed);
  const { busy, error, act } = useAction();

  useEffect(() => {
    void act(async () => {
      setPatch((await (await api.kept(run.id, "patch"))?.text()) ?? null);
      setFiles(await api.kept(run.id, "results"));
    });
  }, [run.id, act]);

  function download() {
    const link = document.createElement("a");
    link.href = URL.createObjectURL(files!);
    link.download = `${run.project}-${run.id.slice(0, 8)}.tar.gz`;
    link.click();
    URL.revokeObjectURL(link.href);
  }

  return (
    <>
      {patch === "" && <p>The run changed nothing in the project.</p>}
      {patch && (
        <section>
          <div className="title">
            <h2>Changes</h2>
            {run.gitUrl && (pushed
              ? <p>Pushed as <code>{run.branch}</code></p>
              : (
                <button disabled={busy}
                  onClick={() => void act(async () => { await api.act(run.id, "push"); setPushed(true); onChange(); })}>
                  Push as {run.branch}
                </button>
              ))}
          </div>
          {run.gitUrl && !pushed && (
            <p>Read the changes before you push them. Your git server may run what is in them, for example as part of its automatic tests.</p>
          )}
          <Diff text={patch} />
        </section>
      )}
      {files && <p><button className="second" onClick={download}>Download the kept files</button></p>}
      <ErrorNote text={error} />
    </>
  );
}

const SHOWN_LINES = 2000;

function Diff({ text }: { text: string }) {
  const lines = text.split("\n");
  return (
    <pre className="diff" tabIndex={0}>
      {lines.slice(0, SHOWN_LINES).map((line, n) => <span key={n} className={kindOf(line)}>{readable(line) + "\n"}</span>)}
      {lines.length > SHOWN_LINES && `${lines.length - SHOWN_LINES} more lines are not shown`}
    </pre>
  );
}

function kindOf(line: string): string | undefined {
  if (line.startsWith("diff ")) return "file";
  if (line.startsWith("+")) return "added";
  if (line.startsWith("-")) return "removed";
  return undefined;
}

function Log({ id, over }: { id: string; over: boolean }) {
  const entries = useLog(id, over);
  const box = useRef<HTMLPreElement>(null);
  const atEnd = useRef(true);

  // Follows the newest line, unless the person scrolled up to read.
  useLayoutEffect(() => {
    if (box.current && atEnd.current) box.current.scrollTop = box.current.scrollHeight;
  }, [entries]);

  return (
    <section>
      <h2>Log</h2>
      <pre ref={box} className="log" tabIndex={0}
        onScroll={({ currentTarget: it }) => { atEnd.current = it.scrollHeight - it.scrollTop - it.clientHeight < 20; }}>
        {entries.map((entry) => <span key={entry.id} className={entry.stream.toLowerCase()}>{entry.text}</span>)}
      </pre>
    </section>
  );
}

/** Loads the log as it grows. `over` must only be true once the log is complete. */
function useLog(id: string, over: boolean) {
  const [entries, setEntries] = useState<{ id: number; stream: LogEntry["stream"]; text: string }[]>([]);
  const position = useRef({ last: 0, decoders: { EPI: new TextDecoder(), STDOUT: new TextDecoder(), STDERR: new TextDecoder() } });
  const { act } = useAction();

  useEffect(() => {
    let stopped = false;
    let timer: number | undefined;
    async function next() {
      const at = position.current;
      let page: LogEntry[] = [];
      await act(async () => { page = await api.logs(id, at.last); });
      if (stopped) return;
      if (page.length > 0) {
        at.last = page[page.length - 1].id;
        // A character can be split between two entries, which is why the decoders stay.
        const added = page.map(({ id, stream, data }) => ({
          id, stream, text: readable(at.decoders[stream].decode(Uint8Array.from(atob(data), (c) => c.charCodeAt(0)), { stream: true })),
        }));
        setEntries((before) => [...before, ...added]);
      }
      if (page.length > 0 || !over) timer = window.setTimeout(next, page.length > 0 ? 200 : 1000);
    }
    void next();
    return () => {
      stopped = true;
      window.clearTimeout(timer);
    };
  }, [id, over, act]);
  return entries;
}

const KINDS: Record<string, string> = {
  GRANT: "Approved", HOST: "Connection", AI: "AI request", HIDDEN: "Hidden from the AI", WARNING: "Warning",
};

function Audit({ id, over }: { id: string; over: boolean }) {
  const { value: entries } = usePolling<AuditEntry[]>(() => api.audit(id), 5000, () => over);
  if (!entries?.length) return null;
  return (
    <section>
      <h2>What it could and did reach</h2>
      <div className="scroll">
        <table>
          <thead><tr><th>What</th><th>Target</th><th>Allowed</th><th className="number">Times</th></tr></thead>
          <tbody>
            {entries.map((entry) => (
              <tr key={`${entry.kind} ${entry.target} ${entry.allowed}`}>
                <td>{KINDS[entry.kind] ?? entry.kind}</td>
                <td>{readable(entry.target)}</td>
                <td>{entry.allowed ? "Yes" : <span className="status bad">No</span>}</td>
                <td className="number">{entry.times}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </section>
  );
}
