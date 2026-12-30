import { createContext, useCallback, useContext, useEffect, useRef, useState } from "react";
import { LoggedOut, type Run } from "./api";

/** What to do when the backend no longer accepts the session. */
export const OnLoggedOut = createContext<() => void>(() => undefined);

/** Runs an action and remembers whether it is busy and what went wrong. */
export function useAction() {
  const onLoggedOut = useContext(OnLoggedOut);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const act = useCallback(
    async (action: () => Promise<unknown>) => {
      setBusy(true);
      setError(null);
      try {
        await action();
      } catch (e) {
        if (e instanceof LoggedOut) {
          onLoggedOut();
        } else {
          setError((e as Error).message);
        }
      } finally {
        setBusy(false);
      }
    },
    [onLoggedOut],
  );
  return { busy, error, act };
}

/**
 * Loads something now and then again and again, until `isFinal` says that it can't change any more.
 * A failed attempt is shown and repeated. A change of `about` loads again at once.
 */
export function usePolling<T>(load: () => Promise<T>, everyMs: number, isFinal: (value: T) => boolean = () => false,
  about?: unknown) {
  const onLoggedOut = useContext(OnLoggedOut);
  const [value, setValue] = useState<T | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [round, setRound] = useState(0);
  const latest = useRef({ load, isFinal });
  latest.current = { load, isFinal };

  useEffect(() => {
    let stopped = false;
    let timer: number | undefined;
    async function next() {
      let final = false;
      try {
        const loaded = await latest.current.load();
        if (stopped) return;
        setValue(loaded);
        setError(null);
        final = latest.current.isFinal(loaded);
      } catch (e) {
        if (stopped) return;
        if (e instanceof LoggedOut) return onLoggedOut();
        setError((e as Error).message);
      }
      if (!final) timer = window.setTimeout(next, everyMs);
    }
    void next();
    return () => {
      stopped = true;
      window.clearTimeout(timer);
    };
  }, [everyMs, onLoggedOut, round, about]);

  return { value, error, reload: useCallback(() => setRound((n) => n + 1), []) };
}

export function ErrorNote({ text }: { text: string | null }) {
  return text === null ? null : <p className="error" role="alert">{text}</p>;
}

type RunStatus = Pick<Run, "state" | "outcome">;

export const isWaiting = (run: RunStatus) => run.state === "PAUSED" || run.state === "SAVED";
export const isOver = (run: Run) => run.state === "DESTROYED";

export function Status({ run }: { run: RunStatus }) {
  const [text, tone] = describe(run);
  return <span className={`status ${tone}`}>{text}</span>;
}

function describe(run: RunStatus): [string, string] {
  if (run.outcome === "SUCCEEDED") return ["Succeeded", "good"];
  if (run.outcome === "CANCELLED") return ["Cancelled", "quiet"];
  if (run.outcome === "FAILED") return ["Failed", "bad"];
  if (isWaiting(run)) return ["Waiting for you", "attention"];
  switch (run.state) {
    case "REQUESTED": return ["Queued", "quiet"];
    case "PROVISIONING": return ["Creating container", "active"];
    case "PREPARING": return ["Setting up", "active"];
    case "COLLECTING": return ["Saving results", "active"];
    default: return ["Running", "active"];
  }
}

export const dollars = (amount: number) =>
  amount.toLocaleString("en-US", { style: "currency", currency: "USD", minimumFractionDigits: 2, maximumFractionDigits: 4 });

export function duration(seconds: number): string {
  const rounded = Math.max(0, Math.round(seconds));
  if (rounded < 60) return `${rounded} s`;
  if (rounded < 3600) return `${Math.floor(rounded / 60)} min ${rounded % 60} s`;
  return `${Math.floor(rounded / 3600)} h ${Math.floor((rounded % 3600) / 60)} min`;
}

export function dateTime(time: string): string {
  return new Date(time).toLocaleString(undefined, { dateStyle: "medium", timeStyle: "short" });
}

/** Text from a container, without the characters that would change what a terminal shows. */
export function readable(text: string): string {
  return text.replace(/\u001b\[[0-9;?]*[@-~]/g, "").replace(/[\u0000-\u0008\u000b-\u001f\u007f]/g, "");
}
