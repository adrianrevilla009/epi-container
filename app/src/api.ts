/** The backend's API, as far as the app uses it. */

export type State =
  | "REQUESTED" | "PROVISIONING" | "PREPARING" | "RUNNING" | "PAUSED" | "SAVED" | "COLLECTING" | "FAILED" | "DESTROYED";

export interface Run {
  id: string;
  project: string;
  source: string;
  workflow: string;
  runner: string;
  branch: string | null;
  state: State;
  outcome: "SUCCEEDED" | "FAILED" | "CANCELLED" | null;
  reason: string | null;
  waitingFor: string | null;
  gitUrl: string | null;
  gitCommit: string | null;
  pushed: boolean;
  /** What started it, if it was not a person. */
  cause: string | null;
  createdAt: string;
  finishedAt: string | null;
}

export interface LogEntry {
  id: number;
  stream: "EPI" | "STDOUT" | "STDERR";
  /** base64 */
  data: string;
}

export interface AuditEntry {
  kind: string;
  target: string;
  allowed: boolean;
  times: number;
}

export interface Project {
  url: string;
  commit: string;
  workflows: { name: string; inputs: string[] }[];
  runners: string[];
}

export interface StartRequest {
  url: string;
  commit: string;
  workflow: string;
  runner: string;
  inputs: Record<string, string>;
}

export interface Approval {
  source: string;
  requests: string[];
}

export interface ProjectCost {
  source: string;
  project: string;
  runner: string;
  runs: number;
  seconds: number;
  containerCost: number;
  aiCost: number;
}

/** What a person decides about a machine. */
export interface MachineSettings {
  url: string;
  branch: string;
  runner: string;
  idleSeconds: number;
  root: boolean;
  /** Empty for the AI programs' own default. */
  model: string;
  /** Names of skills for the AI programs. One of the person's own begins with its source, such as team:code-style. */
  skills: string[];
  /** Names of programs to install, with a version where there are several, such as java:25. */
  tools: string[];
}

/** A program that Epi can install in a machine. */
export interface Tool {
  name: string;
  title: string;
  group: string;
  /** What is between two ` in this and the note is code. */
  description: string;
  /** What to know before ticking it. */
  note: string | null;
  ai: boolean;
  hosts: string[];
  secrets: { name: string; hosts: string[] }[];
  /** The first is the usual one. The name is empty if there is only one. */
  versions: { name: string; exact: string }[];
}

/** A skill that Epi has a copy of: a public one, or one of the person's own sources. */
export interface Skill {
  name: string;
  group: string;
  description: string;
  /** What to know before ticking it. */
  note: string | null;
  source: string;
  url: string;
  /** Empty for the person's own. */
  licence: string;
  /** About how many it adds to each conversation. */
  tokens: number;
  /** And how many more once the AI uses it. */
  tokensInUse: number;
}

/** A person's own git repository with skills. */
export interface SkillSource {
  name: string;
  url: string;
  branch: string;
  gitCommit: string;
  updatedAt: string;
  /** The names under which they can be ticked. */
  skills: string[];
  leftOut: { path: string; reason: string }[];
  /** What is ticked somewhere, but no longer in the source. */
  gone: string[];
  /** Nothing if no newer commit changes a skill. */
  news: { commit: string; changed: { name: string; kind: SkillChange["kind"] }[] } | null;
  /** Why Epi could not look for a newer commit. */
  newsProblem: string | null;
}

export interface SkillChange {
  name: string;
  kind: "ADDED" | "CHANGED" | "REMOVED";
  /** Why it can't be offered any more. */
  reason: string | null;
  diff: string;
}

/** What is wrong with a repository's files, and what they ask for. */
export interface CheckResult {
  commit: string;
  problems: string[];
  warnings: string[];
  requests: string[];
  workflows: string[];
}

/** A model that a person runs themselves. */
export interface Model {
  name: string;
  url: string;
  model: string;
  context: number;
}

export interface NewBudget {
  /** Nothing for everything. */
  workspace: string | null;
  dollars: number;
  stops: boolean;
}

export interface Budget extends NewBudget {
  spent: number;
  percent: number;
  /** Only changed where Epi is started. */
  fixed: boolean;
}

export interface Alert {
  id: number;
  /** Nothing if it is not about a budget. */
  percent: number | null;
  text: string;
  at: string;
  seen: boolean;
  problem: string | null;
}

/** How a part of Epi was when it was last tried. */
export interface HealthPart {
  name: string;
  title: string;
  /** What does not work without it. */
  effect: string;
  /** Nothing if it works. */
  problem: string | null;
  since: string | null;
  milliseconds: number;
}

export interface HealthReport {
  ok: boolean;
  /** Nothing right after the start. */
  checkedAt: string | null;
  parts: HealthPart[];
}

/** An hour or a day. */
export interface HealthSlot {
  from: string;
  to: string;
  succeeded: number;
  failed: number;
  cancelled: number;
  startSeconds: number | null;
  atOnce: number;
}

export interface Outage {
  /** "epi" for the time in which Epi was not running. */
  part: string;
  startedAt: string;
  endedAt: string | null;
  problem: string;
}

export interface HealthHistory {
  since: string;
  checkedSince: string | null;
  slots: HealthSlot[];
  startSeconds: number | null;
  outages: Outage[];
  failures: { run: string; project: string; workflow: string; reason: string | null; at: string }[];
}

/** In milliseconds: half were at most as slow as `p50`. */
export interface Percentiles {
  p50: number;
  p95: number;
  p99: number;
}

export interface AiTraffic {
  requests: number;
  answered: number;
  /** By the provider, or by one of your own models. */
  failed: number;
  /** By Epi. */
  refused: number;
  /** By the program that asked. */
  stopped: number;
  first: Percentiles | null;
  answer: Percentiles | null;
  epi: Percentiles | null;
  tokensPerSecond: number | null;
  hidden: number;
  suspicious: number;
}

export interface NetworkTraffic {
  opened: number;
  blocked: number;
  failed: number;
}

export interface TrafficSlot {
  from: string;
  to: string;
  ai: AiTraffic;
  network: NetworkTraffic;
}

/** What went through the gateway. */
export interface Traffic {
  since: string;
  ai: AiTraffic;
  network: NetworkTraffic;
  connectP95: number | null;
  slots: TrafficSlot[];
  models: { model: string; own: boolean; ai: AiTraffic }[];
  failures: { by: "PROVIDER" | "EPI" | "CALLER"; error: string; times: number; newest: string }[];
  hidden: { kind: string; requests: number; values: number }[];
  hosts: (NetworkTraffic & { host: string; error: string | null; p95: number | null })[];
}

/** Nothing if nothing was measured then. */
export interface UsageSlot {
  from: string;
  to: string;
  cpu: number | null;
  memoryBytes: number | null;
  diskBytes: number | null;
}

/** What a container used of its machine. */
export interface MachineUsage {
  now: {
    at: string;
    /** How many are busy. */
    cpu: number | null;
    cpuLimit: number;
    memoryBytes: number;
    memoryLimitBytes: number;
    diskBytes: number;
    diskTotalBytes: number;
    /** Whether the disk is only for this container. */
    ownDisk: boolean;
  } | null;
  slots: UsageSlot[];
}

export type TriggerEvent = "SCHEDULE" | "ISSUE" | "PULL_REQUEST";

/** What starts a workflow without a person. */
export interface TriggerSettings {
  event: TriggerEvent;
  url: string;
  branch: string;
  workflow: string;
  runner: string;
  inputs: Record<string, string>;
  /** Empty for issues and pull requests, like the time zone. */
  schedule: string;
  zone: string;
  label: string;
}

/** What a trigger started, or why it did not. */
export interface TriggerItem extends Pick<Run, "outcome"> {
  item: string;
  state: "SKIPPED" | "STARTING" | "STARTED" | "FAILED";
  note: string | null;
  runId: string | null;
  runState: State | null;
  at: string;
}

export interface Trigger extends TriggerSettings {
  name: string;
  paused: boolean;
  nextAt: string;
  problem: string | null;
  newest: TriggerItem[];
}

export interface SavedSettings extends MachineSettings {
  /** Whether a project folder is kept ready for new workspaces. */
  prebuild: boolean;
}

/** A project folder that is ready before somebody needs it. */
export interface Prebuild {
  id: string;
  /** Nothing if the repository could not be read. */
  gitCommit: string | null;
  at: string;
  runId: string | null;
  state: "BUILDING" | "READY" | "FAILED" | "EXPIRED";
  problem: string | null;
}

export interface Configuration extends SavedSettings {
  name: string;
  /** The newest first. */
  prebuilds: Prebuild[];
}

export interface Workspace extends MachineSettings {
  name: string;
  state: "STOPPED" | "STARTING" | "RUNNING" | "STOPPING";
  run: string | null;
  problem: string | null;
}

export interface FileEntry {
  name: string;
  folder: boolean;
}

export interface Folder {
  entries: FileEntry[];
  /** There are too many to show. */
  more: boolean;
}

export interface FileText {
  text: string;
  /** Says later whether somebody else has changed the file. */
  version: string;
}

export interface Match {
  path: string;
  line: number;
  column: number;
  length: number;
  text: string;
}

export interface Repository {
  /** Empty for the project folder itself. */
  path: string;
  branch: string;
  changes: { path: string; kind: "added" | "changed" | "deleted" }[];
  more: boolean;
}

/** What the editor asks of a running workspace, and what it gets. */
export interface FileActions {
  look: [{ folders: string[]; files: string[] }, { folders: Record<string, Folder>; versions: Record<string, string> }];
  read: [{ path: string }, FileText];
  /** As the last commit has it. */
  committed: [{ path: string }, FileText];
  /** An empty version makes a new file. Nothing is written if the file has another version by now. */
  write: [{ path: string; text: string; version: string }, { version: string; conflict?: undefined } | { conflict: true }];
  create: [{ path: string; folder: boolean }, unknown];
  move: [{ path: string; to: string }, unknown];
  delete: [{ path: string }, unknown];
  list: [object, { files: string[]; more: boolean }];
  search: [{ text: string }, { matches: Match[]; more: boolean }];
  changes: [object, { repositories: Repository[] }];
}

/** The project asks for something that nobody approved yet. */
export class ApprovalNeeded extends Error {
  constructor(message: string, readonly requests: string[], readonly approvedBefore: string[]) {
    super(message);
  }
}

export class LoggedOut extends Error {}

// Not a cookie: browsers send cookies to every program on this computer that has a web page, whatever its port.
const SESSION = "epi-session";

export const isLoggedIn = () => localStorage.getItem(SESSION) !== null;

function headers(token: string | null): Record<string, string> {
  return token === null ? {} : { Authorization: `Bearer ${token}` };
}

async function call(method: string, path: string, body?: unknown, token = localStorage.getItem(SESSION)) {
  let response: Response;
  try {
    response = await fetch(path, {
      method,
      headers: { ...headers(token), ...(body === undefined ? {} : { "Content-Type": "application/json" }) },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
  } catch {
    throw new Error("The backend does not answer. Is it running?");
  }
  if (response.ok) {
    return response;
  }
  if (response.status === 401) {
    throw new LoggedOut("Your session has ended");
  }
  const problem = await response.json().catch(() => ({}));
  if (response.status === 409) {
    throw new ApprovalNeeded(problem.detail, problem.requests, problem.approvedBefore);
  }
  throw new Error(problem.detail ?? `The backend answered with status ${response.status}`);
}

const get = async <T>(path: string): Promise<T> => (await call("GET", path)).json();

async function startSession(answer: Promise<Response>) {
  const { session } = await (await answer).json();
  localStorage.setItem(SESSION, session);
}

export const api = {
  loginWithToken: (token: string) => startSession(call("POST", "/v1/session", undefined, token)),
  loginWithCode: (code: string) => startSession(call("POST", "/login", { code }, null)),
  async logout() {
    await call("DELETE", "/v1/session").catch(() => undefined);
    localStorage.removeItem(SESSION);
  },
  forgetSession: () => localStorage.removeItem(SESSION),

  runs: () => get<Run[]>("/v1/runs"),
  run: (id: string) => get<Run>(`/v1/runs/${id}`),
  logs: (id: string, after: number) => get<LogEntry[]>(`/v1/runs/${id}/logs?after=${after}`),
  audit: (id: string) => get<AuditEntry[]>(`/v1/runs/${id}/audit`),
  act: (id: string, action: "pause" | "resume" | "cancel" | "push") => call("POST", `/v1/runs/${id}/${action}`),
  /** @returns nothing if the run kept none */
  async kept(id: string, what: "patch" | "results"): Promise<Blob | null> {
    const response = await fetch(`/v1/runs/${id}/${what}`, { headers: headers(localStorage.getItem(SESSION)) });
    return response.ok ? response.blob() : null;
  },

  look: async (url: string, branch: string): Promise<Project> =>
    (await call("POST", "/v1/projects/look", { url, branch })).json(),
  start: async (request: StartRequest): Promise<Run> => (await call("POST", "/v1/runs", request)).json(),

  approvals: () => get<Approval[]>("/v1/approvals"),
  approve: (approval: Approval) => call("PUT", "/v1/approvals", approval),
  withdraw: (source: string) => call("DELETE", `/v1/approvals?source=${encodeURIComponent(source)}`),

  workspaces: () => get<Workspace[]>("/v1/workspaces"),
  workspace: (name: string) => get<Workspace>(`/v1/workspaces/${name}`),
  createWorkspace: (workspace: MachineSettings & { name: string }) => call("POST", "/v1/workspaces", workspace),
  changeWorkspace: (name: string, change: Omit<MachineSettings, "url">) => call("PATCH", `/v1/workspaces/${name}`, change),
  startWorkspace: (name: string) => call("POST", `/v1/workspaces/${name}/start`),
  stopWorkspace: (name: string) => call("POST", `/v1/workspaces/${name}/stop`),
  deleteWorkspace: (name: string) => call("DELETE", `/v1/workspaces/${name}`),
  /** The ports on which something listens in a running workspace. */
  ports: (name: string) => get<number[]>(`/v1/workspaces/${name}/ports`),
  /** @returns an address that opens the web app on a port once */
  preview: async (name: string, port: number): Promise<string> =>
    (await (await call("POST", `/v1/workspaces/${name}/previews`, { port })).json()).url,
  /** @param used whether a person did it, which keeps the workspace from stopping */
  files: async <A extends keyof FileActions>(name: string, action: A, request: FileActions[A][0], used = true): Promise<FileActions[A][1]> =>
    (await call("POST", `/v1/workspaces/${name}/files/${action}?used=${used}`, request)).json(),
  configurations: () => get<Configuration[]>("/v1/configurations"),
  saveConfiguration: (name: string, settings: SavedSettings) => call("PUT", `/v1/configurations/${name}`, settings),
  prebuild: async (name: string): Promise<Run> => (await call("POST", `/v1/configurations/${name}/prebuild`)).json(),
  deleteConfiguration: (name: string) => call("DELETE", `/v1/configurations/${name}`),
  check: async (settings: MachineSettings): Promise<CheckResult> => (await call("POST", "/v1/configurations/check", settings)).json(),
  tryOut: async (settings: MachineSettings): Promise<Run> => (await call("POST", "/v1/configurations/try", settings)).json(),

  triggers: () => get<Trigger[]>("/v1/triggers"),
  saveTrigger: (name: string, settings: TriggerSettings) => call("PUT", `/v1/triggers/${name}`, settings),
  deleteTrigger: (name: string) => call("DELETE", `/v1/triggers/${name}`),
  actOnTrigger: (name: string, action: "pause" | "resume") => call("POST", `/v1/triggers/${name}/${action}`),
  startTrigger: async (name: string, number: number | null): Promise<Run> =>
    (await call("POST", `/v1/triggers/${name}/start`, { number })).json(),

  skills: () => get<Skill[]>("/v1/skills"),
  skillSources: () => get<SkillSource[]>("/v1/skill-sources"),
  saveSkillSource: (name: string, source: { url: string; branch: string }) => call("PUT", `/v1/skill-sources/${name}`, source),
  lookAtSkillSource: async (name: string): Promise<SkillSource> => (await call("POST", `/v1/skill-sources/${name}/look`)).json(),
  skillNews: (name: string) => get<{ commit: string; changes: SkillChange[] }>(`/v1/skill-sources/${name}/news`),
  /** @param commit whose changes the person has seen */
  updateSkillSource: (name: string, commit: string) => call("POST", `/v1/skill-sources/${name}/update`, { commit }),
  deleteSkillSource: (name: string) => call("DELETE", `/v1/skill-sources/${name}`),
  tools: () => get<Tool[]>("/v1/tools"),
  models: () => get<Model[]>("/v1/models"),
  claudeModels: () => get<string[]>("/v1/models/claude"),
  saveModel: ({ name, ...settings }: Model) => call("PUT", `/v1/models/${name}`, settings),
  deleteModel: (name: string) => call("DELETE", `/v1/models/${name}`),
  testModel: async (name: string): Promise<{ text: string; milliseconds: number }> =>
    (await call("POST", `/v1/models/${name}/test`)).json(),

  budgets: () => get<Budget[]>("/v1/budgets"),
  setBudget: (budget: NewBudget) => call("PUT", "/v1/budgets", budget),
  deleteBudget: (workspace: string | null) => call("DELETE", `/v1/budgets${workspace === null ? "" : `?workspace=${workspace}`}`),
  /** The newest first. */
  alerts: () => get<Alert[]>("/v1/alerts"),
  markAlertsSeen: (newest: number) => call("POST", "/v1/alerts/seen", { newest }),
  testAlert: () => call("POST", "/v1/alerts/test"),
  /** Without a workspace, these are the secrets for all. */
  secrets: (workspace?: string) => get<{ name: string }[]>(`/v1/secrets${workspace ? `?workspace=${workspace}` : ""}`),
  putSecret: (workspace: string | undefined, name: string, value: string) => call("PUT", "/v1/secrets", { workspace, name, value }),
  deleteSecret: (workspace: string | undefined, name: string) =>
    call("DELETE", `/v1/secrets?name=${name}${workspace ? `&workspace=${workspace}` : ""}`),
  runners: () => get<string[]>("/v1/runners"),
  /** A browser can't add a header to a WebSocket, so the session goes as a protocol. */
  terminal(name: string, terminal: string): WebSocket {
    const url = `${location.protocol === "https:" ? "wss" : "ws"}://${location.host}/v1/workspaces/${name}/connect?terminal=${terminal}`;
    const socket = new WebSocket(url, ["epi", `epi.session.${localStorage.getItem(SESSION)}`]);
    socket.binaryType = "arraybuffer";
    return socket;
  },

  health: () => get<HealthReport>("/v1/health"),
  healthHistory: (days: number) => get<HealthHistory>(
    `/v1/health/history?days=${days}&zone=${encodeURIComponent(Intl.DateTimeFormat().resolvedOptions().timeZone)}`),
  traffic: (days: number, workspace?: string) => get<Traffic>(
    `/v1/traffic?days=${days}&zone=${encodeURIComponent(Intl.DateTimeFormat().resolvedOptions().timeZone)}${workspace ? `&workspace=${workspace}` : ""}`),
  usage: (kind: "workspaces" | "runs", id: string, hours: number) => get<MachineUsage>(`/v1/${kind}/${id}/usage?hours=${hours}`),
  costs: (days: number) => get<ProjectCost[]>(`/v1/costs?days=${days}`),
};
