import { useState } from "react";
import type { Skill } from "./api";

interface Props {
  offered: Skill[];
  ticked: string[];
  onChange: (ticked: string[]) => void;
}

/** Skills to tick, in groups that open. A group with a tick in it is open from the start. */
export function SkillPicker({ offered, ticked, onChange }: Props) {
  const [shown, setShown] = useState(false);
  const [search, setSearch] = useState("");
  const [open, setOpen] = useState(() => new Set(offered.filter(({ name }) => ticked.includes(name)).map(({ group }) => group)));
  const words = search.toLowerCase().split(/\s+/).filter(Boolean);
  const found = offered.filter(({ name, group, description, source }) => {
    const text = `${name} ${group} ${description} ${source}`.toLowerCase();
    return words.every((word) => text.includes(word));
  });
  const groups = [...new Set(found.map(({ group }) => group))];
  const tokens = offered.filter(({ name }) => ticked.includes(name)).reduce((sum, each) => sum + each.tokens, 0);

  function toggle(group: string, isOpen: boolean) {
    const next = new Set(open);
    if (isOpen) next.add(group);
    else next.delete(group);
    setOpen(next);
  }

  return (
    <details className="picker" onToggle={(e) => { if (e.target === e.currentTarget) setShown(e.currentTarget.open); }}>
      <summary>Skills for the AI <small>{ticked.length === 0 ? `${offered.length} to choose from` : ticked.length + " ticked"}</small></summary>
      {shown && <>
        <p>
          Instructions from public repositories, which Claude Code and OpenCode follow when they fit. Epi has its own copies,
          so nothing is downloaded, and nothing is added to your project. Those of your own repositories are listed first; add
          one on the page Skills.
        </p>
        <p role="status">
          {ticked.length === 0 ? "None ticked" : `${ticked.length} ticked, about ${tokens.toLocaleString("en")} tokens in each conversation`}
        </p>
        <input aria-label="Search the skills" type="search" placeholder="Search" value={search}
          onChange={(e) => setSearch(e.target.value)} onKeyDown={(e) => { if (e.key === "Enter") e.preventDefault(); }} />
        {groups.length === 0 && <p>No skill has these words</p>}
        {groups.map((group) => {
          const skills = found.filter((each) => each.group === group);
          const count = skills.filter(({ name }) => ticked.includes(name)).length;
          return (
            <details key={group} open={words.length > 0 || open.has(group)}
              onToggle={(e) => { if (words.length === 0) toggle(group, e.currentTarget.open); }}>
              <summary>{group} <small>{count > 0 ? `${count} of ${skills.length}` : skills.length}</small></summary>
              <ul>
                {skills.map((skill) => <Entry key={skill.name} skill={skill} ticked={ticked.includes(skill.name)}
                  onChange={(on) => onChange(on ? [...ticked, skill.name] : ticked.filter((each) => each !== skill.name))} />)}
              </ul>
            </details>
          );
        })}
      </>}
    </details>
  );
}

function Entry({ skill, ticked, onChange }: { skill: Skill; ticked: boolean; onChange: (ticked: boolean) => void }) {
  const { name, description, note, source, url, licence, tokensInUse } = skill;
  return (
    <li>
      <label className="check">
        <input type="checkbox" checked={ticked} onChange={(e) => onChange(e.target.checked)} />
        {name}
      </label>
      <p>{description}{note && <>. <em>{note}</em></>}</p>
      <p className="origin">
        <a href={url} target="_blank" rel="noreferrer">{source}</a>
        {licence && <span>{licence}</span>}
        <span>{tokensInUse.toLocaleString("en")} tokens when used</span>
      </p>
    </li>
  );
}
