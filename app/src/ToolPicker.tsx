import type { Tool } from "./api";

interface Props {
  offered: Tool[];
  /** Names, with a version where there are several, such as java:25. */
  ticked: string[];
  onChange: (ticked: string[]) => void;
}

const nameOf = (tick: string) => tick.split(":")[0];

/** Whether this version of Epi has the tool, and the version of it. */
export const isOffered = (offered: Tool[], tick: string) =>
  offered.some(({ name, versions }) => versions.some((version) => tick === (version.name ? `${name}:${version.name}` : name)));

/** Programs to tick, with all that each of them brings: the tick is also the approval of it. */
export function ToolPicker({ offered, ticked, onChange }: Props) {
  const groups = [...new Set(offered.map(({ group }) => group))];
  return (
    <details className="picker">
      <summary>Tools <small>{ticked.length === 0 ? `${offered.length} to choose from` : `${ticked.length} ticked`}</small></summary>
      <p>
        Epi installs them in the machine, so your project's files don't have to. With a tick you also allow the machine to reach
        the hosts below it.
      </p>
      {groups.map((group) => (
        <section key={group}>
          <h3>{group}</h3>
          <ul>
            {offered.filter((tool) => tool.group === group).map((tool) => (
              <Entry key={tool.name} tool={tool} tick={ticked.find((each) => nameOf(each) === tool.name)}
                onChange={(tick) => onChange([...ticked.filter((each) => nameOf(each) !== tool.name), ...(tick ? [tick] : [])])} />
            ))}
          </ul>
        </section>
      ))}
    </details>
  );
}

function Entry({ tool, tick, onChange }: { tool: Tool; tick: string | undefined; onChange: (tick: string | null) => void }) {
  const { name, title, description, note, ai, hosts, secrets, versions } = tool;
  const several = versions.length > 1;
  const chosen = versions.find((version) => tick === `${name}:${version.name}`) ?? versions[0];
  return (
    <li>
      <div className="tool">
        <label className="check">
          <input type="checkbox" checked={tick !== undefined}
            onChange={(e) => onChange(e.target.checked ? (several ? `${name}:${chosen.name}` : name) : null)} />
          {title}
        </label>
        {several && (
          <select aria-label={`Version of ${title}`} value={chosen.name} onChange={(e) => onChange(`${name}:${e.target.value}`)}>
            {versions.map((version) => <option key={version.name}>{version.name}</option>)}
          </select>
        )}
      </div>
      <p><Text of={description} />. {note && <em><Text of={note} />.</em>}</p>
      {secrets.map((secret) => (
        <p key={secret.name}>
          Needs the secret <code>{secret.name}</code>, which you enter under Secrets. Only {secret.hosts.join(", ")} get it.
        </p>
      ))}
      {ai && <p>Uses the AI, paid with your key, or one of your own models.</p>}
      <p className="origin"><span>{chosen.exact}</span><span>Reaches {hosts.join(", ")}</span></p>
    </li>
  );
}

/** With what is between two ` as code. */
function Text({ of }: { of: string }) {
  return of.split("`").map((part, i) => (i % 2 ? <code key={i}>{part}</code> : part));
}
