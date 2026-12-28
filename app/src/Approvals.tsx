import { api } from "./api";
import { ErrorNote, useAction, usePolling } from "./shared";

export function Approvals() {
  const { value: approvals, error, reload } = usePolling(api.approvals, 10_000);
  const withdrawing = useAction();
  return (
    <>
      <h1>Approvals</h1>
      <p>What each project may reach outside its containers. If a project asks for anything else, its next run asks you first.</p>
      <ErrorNote text={error ?? withdrawing.error} />
      {approvals?.length === 0 && <p>You have not approved anything yet.</p>}
      {approvals?.map(({ source, requests }) => (
        <section className="card" key={source}>
          <div className="title">
            <h2>{source}</h2>
            <button className="second" disabled={withdrawing.busy}
              onClick={() => void withdrawing.act(async () => { await api.withdraw(source); reload(); })}>
              Withdraw
            </button>
          </div>
          <ul className="requests">{requests.map((line) => <li key={line}>{line}</li>)}</ul>
        </section>
      ))}
    </>
  );
}
