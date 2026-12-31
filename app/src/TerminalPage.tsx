import { FitAddon } from "@xterm/addon-fit";
import { Terminal } from "@xterm/xterm";
import "@xterm/xterm/css/xterm.css";
import { useCallback, useEffect, useRef, useState } from "react";
import { api } from "./api";
import { Machine, ThroughTheGateway } from "./Machine";
import { ErrorNote, useAction, usePolling } from "./shared";

export function TerminalPage({ name }: { name: string }) {
  const { value: workspace, error } = usePolling(useCallback(() => api.workspace(name), [name]), 2000);
  const [terminals, setTerminals] = useState(["main"]);
  const [shown, setShown] = useState("main");

  function add() {
    const next = `terminal-${terminals.length + 1}`;
    setTerminals([...terminals, next]);
    setShown(next);
  }

  return (
    <>
      <div className="title">
        <h1>{name}</h1>
        <div className="actions">
          {workspace?.state === "RUNNING" && <a className="button" href={`#/workspaces/${name}/files`}>Open the editor</a>}
          <a href="#/workspaces">All workspaces</a>
        </div>
      </div>
      <ErrorNote text={error} />
      {workspace && workspace.state !== "RUNNING" && <p>This workspace is {workspace.state.toLowerCase()}.</p>}
      {workspace?.state === "RUNNING" && (
        <>
          <Previews workspace={name} />
          <div className="actions tabs">
            {terminals.map((each) => (
              <button key={each} className={each === shown ? "" : "second"} onClick={() => setShown(each)}>{each}</button>
            ))}
            <button className="plain" onClick={add}>New terminal</button>
          </div>
          <Screen key={shown} workspace={name} terminal={shown} />
          <p><small>
            What runs in a terminal goes on when you close this page. To connect VS Code itself or another editor,
            add the output of <code>epi ssh-config {name}</code> to <code>~/.ssh/config</code>.
          </small></p>
        </>
      )}
      {workspace && <Machine kind="workspaces" id={name} over={workspace.state !== "RUNNING"} />}
      {workspace && <ThroughTheGateway workspace={name} />}
    </>
  );
}

/** Links to the web apps that run in the workspace. */
function Previews({ workspace }: { workspace: string }) {
  const { value: ports, error: unknown } = usePolling(useCallback(() => api.ports(workspace), [workspace]), 5000);
  const { busy, error, act } = useAction();

  function open(port: number) {
    // Browsers only allow a new tab right at the click, so it opens before its address is known.
    const tab = window.open("about:blank");
    if (tab) tab.opener = null; // what an AI wrote gets no hold of this page
    void act(async () => {
      try {
        const url = await api.preview(workspace, port);
        if (!tab) throw new Error("Your browser blocked the new tab. Allow it for this page and try again");
        tab.location.replace(url);
      } catch (e) {
        tab?.close();
        throw e;
      }
    });
  }

  return (
    <section aria-label="App preview">
      <h2>App preview</h2>
      {ports?.length === 0 && <p>Nothing listens on a port yet. Start your web app in a terminal, and it appears here.</p>}
      {ports !== null && ports.length > 0 && (
        <div className="actions">
          {ports.map((port) => (
            <button key={port} className="second" disabled={busy} onClick={() => open(port)}>Open port {port}</button>
          ))}
          <small>Only you can open it, from here.</small>
        </div>
      )}
      <ErrorNote text={error ?? unknown} />
    </section>
  );
}

export function Screen({ workspace, terminal }: { workspace: string; terminal: string }) {
  const place = useRef<HTMLDivElement>(null);
  const [closed, setClosed] = useState<string | null>(null);
  const [round, setRound] = useState(0);

  useEffect(() => {
    setClosed(null);
    const screen = new Terminal({ cursorBlink: true, fontSize: 13, scrollback: 5000 });
    const fit = new FitAddon();
    screen.loadAddon(fit);
    screen.open(place.current!);
    fit.fit();
    const socket = api.terminal(workspace, terminal);

    // A frame is its kind (0 is what is typed, 1 the window's size), its length in two bytes, and its content.
    // What somebody types while the connection opens is sent when it is open, not lost.
    const early: Uint8Array<ArrayBuffer>[] = [];
    function send(kind: number, content: Uint8Array) {
      const frame = new Uint8Array(content.length + 3);
      frame.set([kind, content.length >> 8, content.length & 255]);
      frame.set(content, 3);
      if (socket.readyState === WebSocket.CONNECTING) early.push(frame);
      else if (socket.readyState === WebSocket.OPEN) socket.send(frame);
    }
    function sendSize() {
      send(1, new Uint8Array([screen.cols >> 8, screen.cols & 255, screen.rows >> 8, screen.rows & 255]));
    }
    const typed = screen.onData((data) => {
      const bytes = new TextEncoder().encode(data);
      for (let start = 0; start < bytes.length; start += 30_000) send(0, bytes.subarray(start, start + 30_000));
    });
    const resized = screen.onResize(sendSize);
    const observer = new ResizeObserver(() => fit.fit());
    observer.observe(place.current!);
    screen.focus();
    socket.onopen = () => {
      sendSize();
      early.splice(0).forEach((frame) => socket.send(frame));
    };
    socket.onmessage = (event) => screen.write(new Uint8Array(event.data as ArrayBuffer));
    socket.onclose = (event) => setClosed(event.reason || "The terminal was closed.");

    return () => {
      socket.onclose = null;
      observer.disconnect();
      typed.dispose();
      resized.dispose();
      socket.close();
      screen.dispose();
    };
  }, [workspace, terminal, round]);

  return (
    <>
      <div className="terminal" ref={place} />
      {closed && <p>{closed} <button className="second" onClick={() => setRound(round + 1)}>Connect again</button></p>}
    </>
  );
}
