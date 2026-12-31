alter table skill_sources
    -- JSON: a newer commit, and what it changes in the skills. Null if there is none
    add column news text,
    -- why the repository could not be looked at
    add column news_problem text;
