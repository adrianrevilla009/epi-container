import type { ReactNode } from "react";
import { api, type Percentiles, type Traffic, type TrafficSlot } from "./api";
import { axisMillis, Chart, count, millis, roundUpMillis, slotName, Tile, type Series } from "./charts";
import { dateTime, ErrorNote, usePolling } from "./shared";

const REQUESTS: Series<TrafficSlot>[] = [
  { name: "Failed", tone: "bad", of: (slot) => slot.ai.failed },
  { name: "Answered", tone: "main", of: (slot) => slot.ai.answered },
  { name: "Refused or stopped", tone: "other", of: (slot) => slot.ai.refused + slot.ai.stopped },
];
const CONNECTIONS: Series<TrafficSlot>[] = [
  { name: "Failed", tone: "bad", of: (slot) => slot.network.failed },
  { name: "Opened", tone: "main", of: (slot) => slot.network.opened },
  { name: "Blocked", tone: "other", of: (slot) => slot.network.blocked },
];
const HIDDEN: Series<TrafficSlot>[] = [{ name: "With something hidden", tone: "main", of: (slot) => slot.ai.hidden }];
const times = (of: (slot: TrafficSlot) => Percentiles | null): Series<TrafficSlot>[] => [
  { name: "Median", tone: "main", of: (slot) => of(slot)?.p50 ?? null },
  { name: "95% are faster", tone: "second", of: (slot) => of(slot)?.p95 ?? null },
];
const FIRST = times((slot) => slot.ai.first);
const ANSWER = times((slot) => slot.ai.answer);
const EPI = times((slot) => slot.ai.epi);

const ERRORS: Record<string, string> = {
  unreachable: "It could not be reached",
  broken_answer: "The answer broke off",
  unknown_error: "It sent an error in its answer",
  overloaded_error: "It is overloaded",
  rate_limit_error: "Too many requests or tokens for your account",
  authentication_error: "It does not accept the key",
  permission_error: "The key may not do this",
  invalid_request_error: "It does not accept the request",
  not_found_error: "It does not know the model or the address",
  billing_error: "There is a problem with the payment",
  api_error: "It had a fault of its own",
  timeout_error: "It took too long",
  not_allowed: "The project may not use the AI, or not this address",
  no_key: "There is no key for the AI provider",
  prompt_injection: "It had signs of a prompt injection",
  too_large: "It was too large",
  unreadable: "Epi could not read it, so it did not go out",
  internal: "Epi had a fault of its own",
  stopped: "The program did not wait for the end",
  not_found: "There is no such host",
  private_address: "It has a private address",
};
const KINDS: Record<string, string> = {
  SECRET: "Secrets", EMAIL: "Email addresses", PHONE: "Phone numbers", CARD: "Card numbers", IBAN: "Bank accounts", SSN: "Social security numbers",
};
const BY = { PROVIDER: "Failed", EPI: "Refused by Epi", CALLER: "Stopped" };

const errorName = (error: string) => ERRORS[error] ?? error.replace(/^status_(\d+)$/, "It answered with status $1");
const time = (ms: number | null | undefined) => (ms === null || ms === undefined ? "–" : millis(ms));

/** @returns never "0%" if there was one */
export function percent(part: number, whole: number): string {
  if (whole === 0) return "–";
  const share = (part / whole) * 100;
  return part > 0 && share < 0.1 ? "< 0.1%" : `${Math.round(share * 10) / 10}%`;
}

/** What went through the gateway: AI requests and connections. */
export function Middleware({ days }: { days: number }) {
  const { value: loaded, error } = usePolling(async () => ({ days, traffic: await api.traffic(days) }), 15_000, undefined, days);
  return (
    <>
      <ErrorNote text={error} />
      {loaded && (
        <div className={loaded.days !== days ? "stale" : undefined}>
          <Ai traffic={loaded.traffic} />
          <Hiding traffic={loaded.traffic} />
          <Network traffic={loaded.traffic} />
        </div>
      )}
    </>
  );
}

function Table({ head, children }: { head: (string | { number: string } | { wide: string })[]; children: ReactNode }) {
  return (
    <div className="scroll">
      <table>
        <thead>
          <tr>
            {head.map((cell, i) => typeof cell === "string" ? <th key={i}>{cell}</th>
              : "number" in cell ? <th key={i} className="number">{cell.number}</th> : <th key={i} className="wide">{cell.wide}</th>)}
          </tr>
        </thead>
        <tbody>{children}</tbody>
      </table>
    </div>
  );
}

function Ai({ traffic }: { traffic: Traffic }) {
  const { ai, slots, models, failures } = traffic;
  const own = [["Until the first word", ai.first], ["Until the end of the answer", ai.answer], ["Added by Epi", ai.epi]] as const;
  return (
    <section>
      <h2>AI requests</h2>
      <div className="tiles">
        <Tile name="Requests" value={count(ai.requests)} note={`${count(ai.refused)} refused, ${count(ai.stopped)} stopped`} />
        <Tile name="Error rate" value={percent(ai.failed, ai.failed + ai.answered)} note={`${count(ai.failed)} failed at the provider`} />
        <Tile name="Until the first word" value={time(ai.first?.p50)} note={ai.first ? `median, 95% in ${time(ai.first.p95)}` : undefined} />
        <Tile name="Added by Epi" value={time(ai.epi?.p50)} note={ai.epi ? `median, 95% in ${time(ai.epi.p95)}` : undefined} />
      </div>
      <div className="charts two">
        <Chart title="How they ended" slots={slots} series={REQUESTS} show={count} />
        <Chart title="Until the first word" slots={slots} series={FIRST} show={millis} end={roundUpMillis} axis={axisMillis} lines />
        <Chart title="Until the end of the answer" slots={slots} series={ANSWER} show={millis} end={roundUpMillis} axis={axisMillis} lines />
        <Chart title="Added by Epi" slots={slots} series={EPI} show={millis} end={roundUpMillis} axis={axisMillis} lines />
      </div>
      <h3>Percentiles</h3>
      <Table head={["Time", { number: "50%" }, { number: "95%" }, { number: "99%" }]}>
        {own.map(([name, value]) => (
          <tr key={name}>
            <td>{name}</td><td className="number">{time(value?.p50)}</td><td className="number">{time(value?.p95)}</td>
            <td className="number">{time(value?.p99)}</td>
          </tr>
        ))}
      </Table>
      {models.length > 0 && (
        <>
          <h3>By model</h3>
          <Table head={["Model", { number: "Messages" }, { number: "Error rate" }, { number: "First word" }, { number: "95%" }, { number: "Whole answer" }, { number: "95%" }, { number: "Tokens per second" }]}>
            {models.map(({ model, own, ai }) => (
              <tr key={`${own} ${model}`}>
                <td>{model}{own && <small>your own</small>}</td><td className="number">{count(ai.requests)}</td>
                <td className="number">{percent(ai.failed, ai.failed + ai.answered)}</td>
                <td className="number">{time(ai.first?.p50)}</td><td className="number">{time(ai.first?.p95)}</td>
                <td className="number">{time(ai.answer?.p50)}</td><td className="number">{time(ai.answer?.p95)}</td>
                <td className="number">{ai.tokensPerSecond === null ? "–" : count(Math.round(ai.tokensPerSecond))}</td>
              </tr>
            ))}
          </Table>
        </>
      )}
      <h3>Why requests got no answer</h3>
      {failures.length === 0 ? <p>All got one in this time.</p> : (
        <Table head={["What happened", { wide: "Why" }, { number: "Times" }, "Newest"]}>
          {failures.map((failure) => (
            <tr key={`${failure.by} ${failure.error}`}>
              <td>{BY[failure.by]}</td><td>{errorName(failure.error)}</td><td className="number">{count(failure.times)}</td>
              <td>{dateTime(failure.newest)}</td>
            </tr>
          ))}
        </Table>
      )}
      <details>
        <summary>The graphs as a table</summary>
        <Table head={["From", { number: "Answered" }, { number: "Failed" }, { number: "Refused" }, { number: "Stopped" }, { number: "First word" }, { number: "95%" }, { number: "Whole answer" }, { number: "95%" }, { number: "By Epi" }, { number: "95%" }]}>
          {slots.map((slot) => (
            <tr key={slot.from}>
              <td>{slotName(slot)}</td>
              {[slot.ai.answered, slot.ai.failed, slot.ai.refused, slot.ai.stopped].map((n, i) => <td key={i} className="number">{count(n)}</td>)}
              {[slot.ai.first, slot.ai.answer, slot.ai.epi].flatMap((value) => [value?.p50, value?.p95])
                .map((ms, i) => <td key={i + 4} className="number">{time(ms)}</td>)}
            </tr>
          ))}
        </Table>
      </details>
    </section>
  );
}

function Hiding({ traffic: { ai, slots, hidden } }: { traffic: Traffic }) {
  return (
    <section>
      <h2>Hidden from the AI</h2>
      <div className="tiles">
        <Tile name="Requests with something hidden" value={count(ai.hidden)} note={ai.requests === 0 ? undefined : `${percent(ai.hidden, ai.requests)} of all`} />
        <Tile name="Signs of a prompt injection" value={count(ai.suspicious)} note="requests" />
      </div>
      <div className="charts">
        <Chart title="Requests with something hidden" slots={slots} series={HIDDEN} show={count} />
        <div>
          {hidden.length === 0 ? <p>Nothing was hidden in this time.</p> : (
            <Table head={[{ wide: "Kind" }, { number: "Requests" }, { number: "Values" }]}>
              {hidden.map((each) => (
                <tr key={each.kind}>
                  <td>{KINDS[each.kind] ?? each.kind}</td><td className="number">{count(each.requests)}</td><td className="number">{count(each.values)}</td>
                </tr>
              ))}
            </Table>
          )}
          {hidden.length > 0 && <p className="quiet">A value counts again in each request that has it, and a conversation is sent again with every message.</p>}
        </div>
      </div>
    </section>
  );
}

function Network({ traffic: { network, slots, hosts, connectP95 } }: { traffic: Traffic }) {
  return (
    <section>
      <h2>Network</h2>
      <div className="tiles">
        <Tile name="Connections opened" value={count(network.opened)} note={connectP95 === null ? undefined : `95% within ${time(connectP95)}`} />
        <Tile name="Blocked" value={count(network.blocked)} note="not approved" />
        <Tile name="Failed" value={count(network.failed)} note={network.opened + network.failed === 0 ? undefined : `${percent(network.failed, network.opened + network.failed)} of those allowed`} />
      </div>
      <div className="charts">
        <Chart title="Connections" slots={slots} series={CONNECTIONS} show={count} />
      </div>
      {hosts.length > 0 && (
        <Table head={[{ wide: "Host" }, { number: "Opened" }, { number: "Blocked" }, { number: "Failed" }, { number: "95% within" }]}>
          {hosts.map((host) => (
            <tr key={host.host}>
              <td>{host.host}{host.error !== null && <small>{errorName(host.error)}</small>}</td>
              <td className="number">{count(host.opened)}</td><td className="number">{count(host.blocked)}</td>
              <td className="number">{count(host.failed)}</td><td className="number">{time(host.p95)}</td>
            </tr>
          ))}
        </Table>
      )}
    </section>
  );
}
