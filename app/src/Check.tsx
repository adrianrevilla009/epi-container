import { useState } from "react";
import { api, ApprovalNeeded, type CheckResult, type MachineSettings } from "./api";
import { ErrorNote, useAction } from "./shared";

/** Says what is wrong with a repository's files, and can then try to make its machine. */
export function Check({ settings }: { settings: MachineSettings }) {
  const [result, setResult] = useState<CheckResult | null>(null);
  const [approval, setApproval] = useState<ApprovalNeeded | null>(null);
  const { busy, error, act } = useAction();

  async function check() {
    setResult(null);
    setApproval(null);
    setResult(await api.check(settings));
  }

  async function build() {
    try {
      location.hash = `#/runs/${(await api.tryOut(settings)).id}`;
    } catch (e) {
      if (!(e instanceof ApprovalNeeded)) throw e;
      setApproval(e);
    }
  }

  async function approveAndBuild(requests: string[]) {
    await api.approve({ source: settings.url.replace(/\.git$/, ""), requests });
    await build();
  }

  return (
    <>
      <button className="second" disabled={busy} onClick={() => void act(check)}>{busy && !result ? "Checking" : "Check"}</button>
      {(result || error) && (
        <div className="result" role="status">
          <ErrorNote text={error} />
          {result && (
            <>
              <p className={`status ${result.problems.length > 0 ? "bad" : "good"}`}>
                {result.problems.length > 0 ? "This would not start" : "The files are valid"} <small>Commit {result.commit.slice(0, 10)}</small>
              </p>
              <Lines title="Problems" lines={result.problems} />
              <Lines title="Warnings" lines={result.warnings} />
              <Lines title={approval ? "Approve this for the test? Everything else stays blocked" : "It asks for"} lines={result.requests} />
              <Lines title="Workflows" lines={result.workflows} />
              {result.problems.length === 0 && (approval
                ? <button disabled={busy} onClick={() => void act(() => approveAndBuild(approval.requests))}>Approve and build</button>
                : <button className="second" disabled={busy} onClick={() => void act(build)}>Test the build too</button>)}
            </>
          )}
        </div>
      )}
    </>
  );
}

function Lines({ title, lines }: { title: string; lines: string[] }) {
  return lines.length === 0 ? null : (
    <>
      <h3>{title}</h3>
      <ul className="requests">{lines.map((line) => <li key={line}>{line}</li>)}</ul>
    </>
  );
}
