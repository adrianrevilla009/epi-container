-- A person's own repositories with skills. Epi keeps the skills as they were in one commit.
create table skill_sources (
    name text primary key,
    url text not null,
    branch text not null,
    git_commit text not null,
    -- JSON: which folders with a SKILL.md can't be offered, and why
    left_out text not null,
    updated_at timestamptz not null default now()
);

create table own_skills (
    source text not null references skill_sources on delete cascade,
    name text not null,
    description text not null,
    url text not null,
    tokens int not null,
    tokens_in_use int not null,
    -- JSON: the text of each file, by its name in the skill's folder
    files text not null,
    primary key (source, name)
);
