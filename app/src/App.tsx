import { lazy, Suspense, useCallback, useEffect, useState } from "react";
import { api, isLoggedIn } from "./api";
import { Approvals } from "./Approvals";
import { AlertBanner } from "./Budgets";
import { Configurations } from "./Configurations";
import { Costs } from "./Costs";
import { Health } from "./Health";
import { Login } from "./Login";
import { Models } from "./Models";
import { NewRun } from "./NewRun";
import { RunList } from "./RunList";
import { RunPage } from "./RunPage";
import { SharedSecrets } from "./Secrets";
import { Skills } from "./Skills";
import { TerminalPage } from "./TerminalPage";
import { Triggers } from "./Triggers";
import { Workspaces } from "./Workspaces";
import { OnLoggedOut } from "./shared";

const EditorPage = lazy(() => import("./EditorPage"));

const PAGES = [
  ["#/workspaces", "Workspaces"],
  ["#/configurations", "Configurations"],
  ["#/", "Runs"],
  ["#/triggers", "Triggers"],
  ["#/skills", "Skills"],
  ["#/models", "Models"],
  ["#/secrets", "Secrets"],
  ["#/approvals", "Approvals"],
  ["#/costs", "Costs"],
  ["#/health", "Health"],
] as const;

function useAddress(): string {
  const [address, setAddress] = useState(location.hash || "#/");
  useEffect(() => {
    const update = () => setAddress(location.hash || "#/");
    addEventListener("hashchange", update);
    return () => removeEventListener("hashchange", update);
  }, []);
  return address;
}

export function App() {
  const address = useAddress();
  const [loggedIn, setLoggedIn] = useState(isLoggedIn);
  const onLoggedOut = useCallback(() => {
    api.forgetSession();
    setLoggedIn(false);
  }, []);

  if (!loggedIn || address.startsWith("#login=")) {
    return <Login onDone={() => setLoggedIn(true)} />;
  }
  return (
    <OnLoggedOut value={onLoggedOut}>
      <header>
        <a className="brand" href="#/">Epi</a>
        <nav>
          {PAGES.map(([target, name]) => (
            <a key={target} href={target} aria-current={address === target || (target === "#/health" && address.startsWith(target)) ? "page" : undefined}>{name}</a>
          ))}
        </nav>
        <button className="plain" onClick={() => void api.logout().then(() => setLoggedIn(false))}>Log out</button>
      </header>
      <AlertBanner />
      <main>{page(address)}</main>
    </OnLoggedOut>
  );
}

function page(address: string) {
  const run = /^#\/runs\/([0-9a-f-]{36})$/.exec(address);
  if (run) return <RunPage key={run[1]} id={run[1]} />;
  if (/^#\/(workspaces|new-workspace(\?.*)?)$/.test(address)) return <Workspaces address={address} />;
  const workspace = /^#\/workspaces\/([a-z0-9-]+)$/.exec(address);
  if (workspace) return <TerminalPage key={workspace[1]} name={workspace[1]} />;
  const files = /^#\/workspaces\/([a-z0-9-]+)\/files$/.exec(address);
  if (files) return <Suspense fallback={<p>Loading the editor</p>}><EditorPage key={files[1]} name={files[1]} /></Suspense>;
  switch (address) {
    case "#/configurations": return <Configurations />;
    case "#/triggers": return <Triggers />;
    case "#/skills": return <Skills />;
    case "#/models": return <Models />;
    case "#/secrets": return <SharedSecrets />;
    case "#/new": return <NewRun />;
    case "#/approvals": return <Approvals />;
    case "#/costs": return <Costs />;
    case "#/health": return <Health key="health" middleware={false} />;
    case "#/health/middleware": return <Health key="health" middleware />;
    default: return <RunList />;
  }
}
