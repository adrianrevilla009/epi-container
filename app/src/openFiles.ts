import { api, type FileText } from "./api";
import { monaco } from "./monaco";

type Model = monaco.editor.ITextModel;

/** What a file is compared with: the last commit, or what is on the disk now. */
export type Side = "commit" | "disk";

export interface OpenFile {
  path: string;
  model: Model;
  /** The one on the disk that the text was made from. Empty if there is none. */
  version: string;
  /** The model's state that is on the disk. */
  saved: number;
  saving: boolean;
  /** What happened to the file on the disk while there was something here that is not saved. */
  disk: "same" | "changed" | "gone";
}

export interface Tab {
  /** Also for React. A file can have a tab of its own for each side. */
  id: string;
  file: OpenFile;
  side: Side | null;
  /** The text of that side. */
  before: Model | null;
  view: monaco.editor.ICodeEditorViewState | monaco.editor.IDiffEditorViewState | null;
}

const workspaces = new Map<string, OpenFiles>();

export function openFiles(workspace: string): OpenFiles {
  const known = workspaces.get(workspace) ?? new OpenFiles(workspace);
  workspaces.set(workspace, known);
  return known;
}

addEventListener("beforeunload", (event) => {
  if ([...workspaces.values()].some((each) => each.tabs.some(({ file }) => isChanged(file)))) event.preventDefault();
});

export const isChanged = (file: OpenFile) => file.model.getAlternativeVersionId() !== file.saved;

/**
 * The files of a workspace that are open. They outlive the page, so that nobody loses what they typed by going to
 * another page of the app, or because the workspace stopped.
 */
export class OpenFiles {
  tabs: Tab[] = [];
  shown: Tab | null = null;
  /** Where to put the cursor once the file is shown. */
  target: { tab: Tab; range: monaco.IRange } | null = null;
  /** Whether somebody typed since the last look at the disk. The workspace must not stop meanwhile. */
  typed = false;
  private round = 0;
  private readonly listeners = new Set<() => void>();

  constructor(private readonly workspace: string) {}

  readonly subscribe = (listener: () => void) => {
    this.listeners.add(listener);
    return () => void this.listeners.delete(listener);
  };
  readonly snapshot = () => this.round;

  private changed() {
    this.round++;
    this.listeners.forEach((listener) => listener());
  }

  show(tab: Tab) {
    this.shown = tab;
    this.changed();
  }

  async open(path: string, side: Side | null = null, range?: monaco.IRange) {
    const id = `${side ?? "file"}:${path}`;
    let tab = this.tabs.find((each) => each.id === id);
    if (!tab) {
      const file = this.file(path) ?? (await this.load(path, side === "commit"));
      const before = side && (await this.side(path, side));
      tab = this.tabs.find((each) => each.id === id); // clicked twice
      if (!tab) {
        tab = { id, file: this.file(path) ?? file, side, before, view: null };
        if (tab.file !== file) file.model.dispose();
        this.tabs = [...this.tabs, tab];
      }
    }
    if (range) this.target = { tab, range };
    this.show(tab);
  }

  private file(path: string) {
    return this.tabs.find((each) => each.file.path === path)?.file;
  }

  /** @param orNone whether the file may be gone, as one that was deleted since the last commit */
  private async load(path: string, orNone: boolean): Promise<OpenFile> {
    const { text, version } = orNone ? await this.readOrNone(path) : await api.files(this.workspace, "read", { path });
    const model = createModel(text, this.uri(path, "epi"));
    const file: OpenFile = { path, model, version, saved: model.getAlternativeVersionId(), saving: false, disk: "same" };
    model.onDidChangeContent(() => {
      this.typed = true;
      this.changed();
    });
    return file;
  }

  /** An empty version says that there is no such file. */
  private async readOrNone(path: string): Promise<FileText> {
    const { versions } = await api.files(this.workspace, "look", { folders: [], files: [path] });
    return path in versions ? api.files(this.workspace, "read", { path }) : { text: "", version: "" };
  }

  private async side(path: string, side: Side): Promise<Model> {
    const { text } = side === "commit" ? await api.files(this.workspace, "committed", { path }) : await this.readOrNone(path);
    return createModel(text, this.uri(path, side));
  }

  private uri(path: string, scheme: string) {
    // Two models can't have the same address, and one may be loaded twice at the same moment.
    return monaco.Uri.from({ scheme, authority: this.workspace, path: `/${path}`, query: String(++models) });
  }

  /** @returns whether it is on the disk now. If not, the file says why */
  async save(file: OpenFile): Promise<boolean> {
    if (file.saving) return false;
    file.saving = true;
    this.changed();
    try {
      const state = file.model.getAlternativeVersionId();
      const answer = await api.files(this.workspace, "write", { path: file.path, text: textOf(file.model), version: file.version });
      if (answer.conflict) {
        const { version } = await this.readOrNone(file.path);
        file.disk = version === "" ? "gone" : "changed";
        return false;
      }
      file.version = answer.version;
      file.saved = state;
      file.disk = "same";
      return true;
    } finally {
      file.saving = false;
      this.changed();
    }
  }

  /** Saves a file although it changed on the disk. */
  async overwrite(file: OpenFile) {
    file.version = (await this.readOrNone(file.path)).version;
    if (await this.save(file)) this.closeSide(file, "disk");
  }

  /** Forgets what was typed, and shows what is on the disk. */
  async reload(file: OpenFile) {
    replace(file, await this.readOrNone(file.path));
    this.closeSide(file, "disk");
    this.changed();
  }

  private closeSide(file: OpenFile, side: Side) {
    const tab = this.tabs.find((each) => each.file === file && each.side === side);
    if (!tab) return;
    this.close(tab);
    void this.open(file.path);
  }

  close(tab: Tab) {
    const at = this.tabs.indexOf(tab);
    if (at < 0) return;
    this.tabs = this.tabs.filter((each) => each !== tab);
    if (this.shown === tab) this.shown = this.tabs[Math.min(at, this.tabs.length - 1)] ?? null;
    this.changed();
    // The editor lets go of the models first.
    setTimeout(() => {
      tab.before?.dispose();
      if (!this.file(tab.file.path)) tab.file.model.dispose();
    });
  }

  /** Whether this is the only tab of a file with changes that are not saved. */
  loses(tab: Tab) {
    return isChanged(tab.file) && this.tabs.filter(({ file }) => file === tab.file).length === 1;
  }

  under(path: string) {
    return this.tabs.filter(({ file }) => file.path === path || file.path.startsWith(`${path}/`));
  }

  /** @param versions what is on the disk, as somebody asked for with {@link asked} */
  async compareWithDisk(asked: Map<OpenFile, string>, versions: Record<string, string>) {
    for (const [file, before] of asked) {
      const now = versions[file.path] ?? "";
      // It may have been saved since then.
      if (file.saving || file.version !== before || file.model.isDisposed()) continue;
      if (now === before) {
        if (file.disk !== "same") {
          file.disk = "same";
          this.changed();
        }
      } else if (!isChanged(file) && now !== "") {
        const read = await api.files(this.workspace, "read", { path: file.path }, false).catch(() => null);
        const typed = this.typed;
        if (read && !isChanged(file) && !file.model.isDisposed()) replace(file, read);
        else file.disk = "changed";
        this.typed = typed; // that was not a person
        this.changed();
      } else if (file.disk !== (now === "" ? "gone" : "changed")) {
        file.disk = now === "" ? "gone" : "changed";
        this.changed();
      }
    }
    const tab = this.shown;
    if (tab?.side && tab.before) { // a commit, for example, moves the other side on
      const { text } = tab.side === "commit"
        ? await api.files(this.workspace, "committed", { path: tab.file.path }, false) : await this.readOrNone(tab.file.path);
      if (!tab.before.isDisposed() && textOf(tab.before) !== text) tab.before.setValue(text);
    }
  }

  asked() {
    return new Map(this.tabs.map(({ file }) => [file, file.version]));
  }
}

let models = 0;

function createModel(text: string, uri: monaco.Uri): Model {
  const model = monaco.editor.createModel(text, undefined, uri);
  // On Windows, a file without lines would get that system's line ends.
  if (!text.includes("\n")) model.setEOL(monaco.editor.EndOfLineSequence.LF);
  return model;
}

/** With the invisible mark at the start that some files have. */
const textOf = (model: Model) => model.getValue(monaco.editor.EndOfLinePreference.TextDefined, true);

/** Changes only what is different, so that the cursor stays and the person can undo it. */
function replace(file: OpenFile, { text, version }: FileText) {
  const { model } = file;
  const { CRLF, LF } = monaco.editor.EndOfLineSequence;
  model.setEOL(text.includes("\r\n") ? CRLF : LF);
  const before = model.getValue();
  const after = text.replace(/^\uFEFF/, "");
  let start = 0;
  while (start < before.length && start < after.length && before[start] === after[start]) start++;
  let end = 0;
  while (end < before.length - start && end < after.length - start && before.at(-1 - end) === after.at(-1 - end)) end++;
  // Whole lines, because a place within one can be in the middle of a character.
  start = start === 0 ? 0 : before.lastIndexOf("\n", start - 1) + 1;
  const tail = before.slice(before.length - end);
  end = tail.includes("\n") ? tail.length - tail.indexOf("\n") - 1 : 0;
  model.pushStackElement();
  model.pushEditOperations([], [{
    range: monaco.Range.fromPositions(model.getPositionAt(start), model.getPositionAt(before.length - end)),
    text: after.slice(start, after.length - end),
  }], () => null);
  model.pushStackElement();
  file.version = version;
  file.saved = model.getAlternativeVersionId();
  file.disk = version === "" ? "gone" : "same";
}
