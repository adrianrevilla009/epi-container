import { useCallback, useEffect, useRef, useState, useSyncExternalStore } from "react";
import { api, type Folder, type Match, type Repository } from "./api";
import { monaco } from "./monaco";
import { isChanged, type OpenFile, type OpenFiles, openFiles, type Tab } from "./openFiles";
import { ErrorNote, useAction, usePolling } from "./shared";
import { Screen } from "./TerminalPage";

type Act = (action: () => Promise<unknown>) => Promise<void>;
type Panel = "Files" | "Search" | "Changes";

const LOOK_EVERY = 4000;
const nameOf = (path: string) => path.slice(path.lastIndexOf("/") + 1);
const folderOf = (path: string) => path.slice(0, Math.max(0, path.lastIndexOf("/")));

export default function EditorPage({ name }: { name: string }) {
  const { value: workspace, error: unknown } = usePolling(useCallback(() => api.workspace(name), [name]), 2000);
  const running = workspace?.state === "RUNNING";
  const files = openFiles(name);
  useSyncExternalStore(files.subscribe, files.snapshot);
  const { error, act } = useAction();
  const [panel, setPanel] = useState<Panel>("Files");
  const [terminal, setTerminal] = useState(false);
  const [finding, setFinding] = useState(false);
  const disk = useDisk(name, files, running, panel === "Changes");
  const shown = files.shown;

  const save = useCallback(() => {
    const file = files.shown?.file;
    if (file) void act(() => files.save(file));
  }, [files, act]);

  useEffect(() => {
    function onKey(event: KeyboardEvent) {
      // In a terminal, Ctrl and a letter belong to what runs there.
      const inTerminal = (event.target as Element).closest?.(".terminal") && !event.metaKey;
      if (!(event.ctrlKey || event.metaKey) || event.altKey || inTerminal) return;
      const key = event.key.toLowerCase();
      if (key === "s" && !event.shiftKey) save();
      else if (key === "p" && !event.shiftKey) setFinding(true);
      else if (key === "f" && event.shiftKey) setPanel("Search");
      else return;
      event.preventDefault();
      event.stopPropagation();
    }
    addEventListener("keydown", onKey, true);
    return () => removeEventListener("keydown", onKey, true);
  }, [save]);

  return (
    <div className="editor-page">
      <div className="title">
        <h1>{name}</h1>
        <div className="actions">
          <button className="second" disabled={!running} onClick={() => setFinding(true)}>Go to file</button>
          <button className="second" aria-pressed={terminal} onClick={() => setTerminal(!terminal)}>Terminal</button>
          <button disabled={!running || !shown || shown.file.saving || !isChanged(shown.file)} onClick={save}>Save</button>
          <a href={`#/workspaces/${name}`}>Terminals and preview</a>
        </div>
      </div>
      <ErrorNote text={error ?? unknown ?? disk.error} />
      {workspace && !running && (
        <p>
          This workspace is {workspace.state.toLowerCase()}. What you have open stays here until you close or reload this page.{" "}
          <a href="#/workspaces">All workspaces</a>
        </p>
      )}
      <div className="editor">
        <aside>
          <div className="panels">
            {(["Files", "Search", "Changes"] as const).map((each) => (
              <button key={each} className="plain" aria-pressed={panel === each} onClick={() => setPanel(each)}>{each}</button>
            ))}
          </div>
          {panel === "Files" && <Tree workspace={name} files={files} disk={disk} />}
          {panel === "Search" && <Search workspace={name} files={files} />}
          {panel === "Changes" && <Changes repositories={disk.repositories} files={files} act={act} />}
        </aside>
        <div className="work">
          <Tabs files={files} act={act} />
          {shown && shown.file.disk !== "same" && <Conflict file={shown.file} files={files} act={act} />}
          {shown ? <Code files={files} tab={shown} /> : <p className="hint">Open a file on the left, or press Ctrl+P to find one by its name.</p>}
          {terminal && running && <Screen workspace={name} terminal="main" />}
        </div>
      </div>
      {finding && (
        <GoToFile workspace={name} onClose={() => setFinding(false)}
          onChoose={(path) => { setFinding(false); void act(() => files.open(path)); }} />
      )}
    </div>
  );
}

interface Disk {
  folders: Record<string, Folder>;
  expanded: string[];
  setExpanded: (change: (before: string[]) => string[]) => void;
  repositories: Repository[] | null;
  look: () => Promise<void>;
  error: string | null;
}

/** Looks again and again at what the page shows, because programs in the workspace change files too. */
function useDisk(workspace: string, files: OpenFiles, running: boolean, withChanges: boolean): Disk {
  const [folders, setFolders] = useState<Record<string, Folder>>({});
  const [expanded, setExpanded] = useState<string[]>([""]);
  const [repositories, setRepositories] = useState<Repository[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const newest = useRef(0);

  const look = useCallback(async () => {
    const round = ++newest.current;
    const asked = files.asked();
    const used = files.typed;
    files.typed = false;
    try {
      const [seen, changes] = await Promise.all([
        api.files(workspace, "look", { folders: expanded, files: [...asked.keys()].map((file) => file.path) }, used),
        withChanges ? api.files(workspace, "changes", {}, false) : null,
      ]);
      if (round !== newest.current) return; // another one is on its way
      setFolders(seen.folders);
      if (changes) setRepositories(changes.repositories);
      setError(null);
      await files.compareWithDisk(asked, seen.versions);
    } catch (e) {
      if (round === newest.current) setError((e as Error).message);
    }
  }, [workspace, files, expanded, withChanges]);

  useEffect(() => {
    if (!running) return;
    let timer: number | undefined;
    let stopped = false;
    async function next() {
      if (!document.hidden) await look();
      if (!stopped) timer = window.setTimeout(next, LOOK_EVERY);
    }
    void next();
    return () => {
      stopped = true;
      newest.current++;
      window.clearTimeout(timer);
    };
  }, [running, look]);

  return { folders, expanded, setExpanded, repositories, look, error: running ? error : null };
}

type Asking = { what: "New file" | "New folder" | "Rename"; path: string } | { what: "Delete" };

function Tree({ workspace, files, disk }: { workspace: string; files: OpenFiles; disk: Disk }) {
  const [chosen, setChosen] = useState<{ path: string; folder: boolean } | null>(null);
  const [asking, setAsking] = useState<Asking | null>(null);
  const { busy, error, act } = useAction();

  function choose(path: string, folder: boolean) {
    setChosen({ path, folder });
    setAsking(null);
    if (folder) disk.setExpanded((all) => (all.includes(path) ? all.filter((each) => each !== path) : [...all, path]));
    else void act(() => files.open(path));
  }

  function askForNew(what: "New file" | "New folder") {
    const folder = !chosen ? "" : chosen.folder ? chosen.path : folderOf(chosen.path);
    setAsking({ what, path: folder && `${folder}/` });
  }

  async function carryOut(asked: Asking) {
    if (asked.what === "Delete") {
      await api.files(workspace, "delete", { path: chosen!.path });
      files.under(chosen!.path).forEach((tab) => files.close(tab));
      setChosen(null);
    } else if (asked.what === "Rename") {
      const open = files.under(chosen!.path);
      if (open.some(({ file }) => isChanged(file))) throw new Error("Save the open files there first");
      const from = chosen!.path;
      await api.files(workspace, "move", { path: from, to: asked.path });
      open.forEach((tab) => files.close(tab));
      for (const { file, side } of open) if (!side) await files.open(asked.path + file.path.slice(from.length));
      setChosen({ ...chosen!, path: asked.path });
    } else {
      const folder = asked.what === "New folder";
      await api.files(workspace, "create", { path: asked.path, folder });
      const above = asked.path.split("/").slice(0, folder ? undefined : -1).map((_, i, all) => all.slice(0, i + 1).join("/"));
      disk.setExpanded((all) => [...new Set([...all, ...above])]);
      if (!folder) await files.open(asked.path);
      setChosen({ path: asked.path, folder });
    }
    setAsking(null);
    await disk.look();
  }

  return (
    <>
      <div className="tools">
        <button className="plain" onClick={() => askForNew("New file")}>New file</button>
        <button className="plain" onClick={() => askForNew("New folder")}>New folder</button>
        <button className="plain" disabled={!chosen} onClick={() => setAsking({ what: "Rename", path: chosen!.path })}>Rename</button>
        <button className="plain" disabled={!chosen} onClick={() => setAsking({ what: "Delete" })}>Delete</button>
      </div>
      {asking && (
        <form className="ask" onSubmit={(event) => { event.preventDefault(); void act(() => carryOut(asking)); }}>
          {asking.what === "Delete" ? <p>Delete <code>{chosen!.path}</code>{chosen!.folder && " and all that is in it"}?</p> : (
            <label>
              {asking.what}
              <input autoFocus required value={asking.path} spellCheck={false} autoCapitalize="off"
                onChange={(e) => setAsking({ ...asking, path: e.target.value })} />
            </label>
          )}
          <div className="actions">
            <button className={asking.what === "Delete" ? "danger" : ""} disabled={busy}>
              {asking.what === "Delete" ? "Delete it" : asking.what === "Rename" ? "Rename it" : "Create it"}
            </button>
            <button type="button" className="plain" onClick={() => setAsking(null)}>Back</button>
          </div>
        </form>
      )}
      <ErrorNote text={error} />
      <div className="scrolling" role="tree" aria-label="Files">
        <Level path="" disk={disk} chosen={chosen?.path ?? null} onChoose={choose} />
      </div>
    </>
  );
}

function Level({ path, disk, chosen, onChoose }: {
  path: string; disk: Disk; chosen: string | null; onChoose: (path: string, folder: boolean) => void;
}) {
  const depth = path === "" ? 0 : path.split("/").length;
  const { entries, more } = disk.folders[path] ?? { entries: [], more: false };
  return (
    <>
      {entries.map(({ name, folder }) => {
        const full = path === "" ? name : `${path}/${name}`;
        const open = folder && disk.expanded.includes(full);
        return (
          <div key={name} role="none">
            <button role="treeitem" className="row" title={full} aria-selected={chosen === full} aria-level={depth + 1}
              aria-expanded={folder ? open : undefined} style={{ paddingLeft: `${depth * 0.9 + 0.5}rem` }}
              onClick={() => onChoose(full, folder)}>
              <span className="mark" aria-hidden>{folder ? (open ? "▾" : "▸") : ""}</span>{name}
            </button>
            {open && <Level path={full} disk={disk} chosen={chosen} onChoose={onChoose} />}
          </div>
        );
      })}
      {more && <small>There is more than fits here.</small>}
    </>
  );
}

function Search({ workspace, files }: { workspace: string; files: OpenFiles }) {
  const [text, setText] = useState("");
  const [found, setFound] = useState<{ matches: Match[]; more: boolean } | null>(null);
  const { busy, error, act } = useAction();
  const byFile = Map.groupBy(found?.matches ?? [], (match) => match.path);
  return (
    <>
      <form className="ask" onSubmit={(event) => {
        event.preventDefault();
        void act(async () => setFound(await api.files(workspace, "search", { text })));
      }}>
        <label>
          Text in files
          <input autoFocus required value={text} spellCheck={false} onChange={(e) => setText(e.target.value)} />
        </label>
        <button disabled={busy}>{busy ? "Searching" : "Search"}</button>
      </form>
      <ErrorNote text={error} />
      <div className="scrolling" role="region" aria-label="Search results">
        {found?.matches.length === 0 && <p>Nothing found.</p>}
        {[...byFile].map(([path, matches]) => (
          <div key={path}>
            <p className="path" title={path}>{nameOf(path)}<small>{folderOf(path)}</small></p>
            {matches.map((match) => (
              <button key={match.line} className="row" onClick={() => void act(() => files.open(path, null,
                new monaco.Range(match.line, match.column, match.line, match.column + match.length)))}>
                <span className="mark">{match.line}</span>{match.text}
              </button>
            ))}
          </div>
        ))}
        {found?.more && <p>There is more than this. Search for something longer.</p>}
      </div>
    </>
  );
}

const LETTER = { added: "A", changed: "M", deleted: "D" };

function Changes({ repositories, files, act }: { repositories: Repository[] | null; files: OpenFiles; act: Act }) {
  return (
    <div className="scrolling" role="region" aria-label="Changes since the last commit">
      {repositories?.length === 0 && <p>There is no git repository in the project folder.</p>}
      {repositories?.map(({ path, branch, changes, more }) => (
        <div key={path}>
          <p className="path">{path || "Project folder"} <small>{branch}</small></p>
          {changes.length === 0 && <p>Nothing changed since the last commit.</p>}
          {changes.map((change) => (
            <button key={change.path} className="row" title={`${change.path} (${change.kind})`}
              onClick={() => void act(() => files.open(change.path, "commit"))}>
              <span className={`mark ${change.kind}`} aria-label={change.kind}>{LETTER[change.kind]}</span>
              {nameOf(change.path)}<small>{folderOf(path ? change.path.slice(path.length + 1) : change.path)}</small>
            </button>
          ))}
          {more && <small>There is more than fits here.</small>}
        </div>
      ))}
    </div>
  );
}

function Tabs({ files, act }: { files: OpenFiles; act: Act }) {
  const [closing, setClosing] = useState<Tab | null>(null);

  function close(tab: Tab) {
    if (files.loses(tab)) {
      files.show(tab);
      setClosing(tab);
    } else {
      setClosing(null);
      files.close(tab);
    }
  }

  return (
    <>
      <div className="tabs" role="tablist" aria-label="Open files">
        {files.tabs.map((tab) => {
          const { file, side } = tab;
          const name = nameOf(file.path) + (side === "commit" ? " (changes)" : side === "disk" ? " (compared)" : "");
          return (
            <span key={tab.id} className="tab">
              <button role="tab" aria-selected={tab === files.shown} title={file.path} onClick={() => files.show(tab)}>
                {name}{isChanged(file) && <span className="unsaved" aria-label="not saved"> ●</span>}
              </button>
              <button className="close" aria-label={`Close ${name}`} onClick={() => close(tab)}>×</button>
            </span>
          );
        })}
      </div>
      {closing && files.tabs.includes(closing) && isChanged(closing.file) && (
        <div className="note" role="alert">
          <span><code>{closing.file.path}</code> has changes that are not saved.</span>
          <button onClick={() => void act(async () => { if (await files.save(closing.file)) files.close(closing); })}>Save and close</button>
          <button className="danger" onClick={() => files.close(closing)}>Close without saving</button>
          <button className="plain" onClick={() => setClosing(null)}>Back</button>
        </div>
      )}
    </>
  );
}

function Conflict({ file, files, act }: { file: OpenFile; files: OpenFiles; act: Act }) {
  return (
    <div className="note" role="alert">
      {file.disk === "gone" ? (
        <>
          <span>This file was deleted in the workspace.</span>
          <button onClick={() => void act(() => files.overwrite(file))}>Save it again</button>
        </>
      ) : (
        <>
          <span>Something else changed this file since you opened it.</span>
          {files.shown?.side !== "disk" && <button onClick={() => void act(() => files.open(file.path, "disk"))}>Compare</button>}
          <button className="second" onClick={() => void act(() => files.reload(file))}>Take the new one</button>
          <button className="danger" onClick={() => void act(() => files.overwrite(file))}>Replace it with mine</button>
        </>
      )}
    </div>
  );
}

const OPTIONS = { automaticLayout: true, fixedOverflowWidgets: true, fontSize: 13, scrollBeyondLastLine: false } as const;

function Code({ files, tab }: { files: OpenFiles; tab: Tab }) {
  const place = useRef<HTMLDivElement>(null);
  const target = files.target?.tab === tab ? files.target : null;
  const code = useRef<monaco.editor.ICodeEditor>(null);

  useEffect(() => {
    const label = tab.file.path;
    let shown: monaco.editor.IStandaloneCodeEditor | monaco.editor.IStandaloneDiffEditor;
    if (tab.before) {
      const both = monaco.editor.createDiffEditor(place.current!, {
        ...OPTIONS, originalAriaLabel: `${label} before`, modifiedAriaLabel: label, renderSideBySideInlineBreakpoint: 700,
        hideUnchangedRegions: { enabled: true },
      });
      both.setModel({ original: tab.before, modified: tab.file.model });
      if (tab.view) both.restoreViewState(tab.view as monaco.editor.IDiffEditorViewState);
      code.current = both.getModifiedEditor();
      shown = both;
    } else {
      const one = monaco.editor.create(place.current!, { ...OPTIONS, model: tab.file.model, ariaLabel: label });
      if (tab.view) one.restoreViewState(tab.view as monaco.editor.ICodeEditorViewState);
      code.current = one;
      shown = one;
    }
    shown.focus();
    return () => {
      tab.view = shown.saveViewState();
      shown.dispose(); // not the models, which stay open
    };
  }, [tab]);

  useEffect(() => {
    if (!target) return;
    code.current!.setSelection(target.range);
    code.current!.revealRangeInCenter(target.range);
    code.current!.focus();
    files.target = null;
  }, [files, target]);

  return <div className="code" ref={place} />;
}

const MOST_SHOWN = 50;

/** The best ones first: those with the text in their name, and then the shorter ones. */
function matching(paths: string[], wanted: string): string[] {
  const text = wanted.toLowerCase().replaceAll(" ", "");
  const ranked: [number, string][] = [];
  for (const path of paths) {
    const lower = path.toLowerCase();
    let at = -1;
    if (![...text].every((letter) => (at = lower.indexOf(letter, at + 1)) >= 0)) continue;
    const rank = nameOf(lower).startsWith(text) ? 0 : nameOf(lower).includes(text) ? 1 : lower.includes(text) ? 2 : 3;
    ranked.push([rank * 10_000 + path.length, path]);
  }
  return ranked.sort(([a], [b]) => a - b).slice(0, MOST_SHOWN).map(([, path]) => path);
}

function GoToFile({ workspace, onChoose, onClose }: {
  workspace: string; onChoose: (path: string) => void; onClose: () => void;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const [paths, setPaths] = useState<string[] | null>(null);
  const [wanted, setWanted] = useState("");
  const [at, setAt] = useState(0);
  const { error, act } = useAction();
  useEffect(() => {
    dialog.current!.showModal();
    void act(async () => setPaths((await api.files(workspace, "list", {})).files));
  }, [workspace, act]);
  const found = matching(paths ?? [], wanted);

  function onKey(event: React.KeyboardEvent) {
    const step = { ArrowDown: 1, ArrowUp: -1 }[event.key];
    if (step) {
      event.preventDefault();
      setAt(Math.max(0, Math.min(found.length - 1, at + step)));
    } else if (event.key === "Enter" && found[at]) {
      event.preventDefault();
      onChoose(found[at]);
    }
  }

  return (
    <dialog ref={dialog} className="find" aria-label="Go to file" onClose={onClose}
      onClick={(event) => { if (event.target === dialog.current) onClose(); }}>
      <input autoFocus placeholder="Part of a file's name" aria-label="File name" value={wanted} spellCheck={false}
        onChange={(e) => { setWanted(e.target.value); setAt(0); }} onKeyDown={onKey} />
      <ErrorNote text={error} />
      <div className="scrolling">
        {found.map((path, i) => (
          <button key={path} className="row" aria-current={i === at} tabIndex={-1} onClick={() => onChoose(path)}
            ref={(row) => { if (i === at) row?.scrollIntoView({ block: "nearest" }); }}>
            {nameOf(path)}<small>{folderOf(path)}</small>
          </button>
        ))}
        {paths !== null && found.length === 0 && <p>No file has this name.</p>}
      </div>
    </dialog>
  );
}
