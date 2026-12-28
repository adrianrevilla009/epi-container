import { api } from "./api";
import { dateTime, ErrorNote, Status, usePolling } from "./shared";

export function RunList() {
  const { value: runs, error } = usePolling(api.runs, 2000);
  return (
    <>
      <div className="title">
        <h1>Runs</h1>
        <a className="button" href="#/new">New run</a>
      </div>
      <ErrorNote text={error} />
      {runs?.length === 0 && <p>There are no runs yet. Start one with a project's git address.</p>}
      {runs !== null && runs.length > 0 && (
        <div className="scroll">
          <table>
            <thead><tr><th>Project</th><th>State</th><th>Workflow</th><th>Where</th><th>Started</th></tr></thead>
            <tbody>
              {runs.map((run) => (
                <tr key={run.id}>
                  <td><a href={`#/runs/${run.id}`}>{run.project}</a></td>
                  <td><Status run={run} /></td>
                  <td>{run.workflow}</td>
                  <td>{run.runner}</td>
                  <td>{dateTime(run.createdAt)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </>
  );
}
