package dev.epi.controlplane;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** A person's own sources, and the copies of their skills. */
@Repository
class SkillSourceStore implements Skills.Own {

    /** @param path of its folder in the repository */
    record LeftOut(String path, String reason) {}

    /** What a newer commit has. Without changes if none of them is in a skill. */
    record News(String commit, List<SkillChanges.Change> changes) {}

    /**
     * @param news null if there is no newer commit that Epi knows of
     * @param newsProblem why the repository could not be looked at; or null
     */
    record Source(String name, String url, String branch, String gitCommit, Instant updatedAt, List<LeftOut> leftOut, News news,
            String newsProblem) {}

    /** @param name of its folder, without the source */
    record Copy(String name, String description, String url, int tokens, int tokensInUse, Map<String, String> files) {}

    /** @param where such as "the workspace demo" */
    record Tick(String where, String skill) {}

    private final JdbcClient db;
    private final JsonMapper json = new JsonMapper();

    SkillSourceStore(JdbcClient db) {
        this.db = db;
    }

    List<Source> all() {
        return db.sql("select * from skill_sources order by name").query((row, number) -> new Source(row.getString("name"),
                row.getString("url"), row.getString("branch"), row.getString("git_commit"),
                row.getTimestamp("updated_at").toInstant(),
                json.readValue(row.getString("left_out"), new TypeReference<List<LeftOut>>() {}),
                row.getString("news") == null ? null : json.readValue(row.getString("news"), News.class),
                row.getString("news_problem"))).list();
    }

    Optional<Source> find(String name) {
        return all().stream().filter(source -> source.name().equals(name)).findFirst();
    }

    /** Replaces the source of this name and all of its skills. */
    @Transactional
    void save(String name, String url, String branch, String commit, List<LeftOut> leftOut, List<Copy> skills) {
        db.sql("""
                insert into skill_sources (name, url, branch, git_commit, left_out) values (?, ?, ?, ?, ?)
                on conflict (name) do update set url = excluded.url, branch = excluded.branch,
                    git_commit = excluded.git_commit, left_out = excluded.left_out, updated_at = now(),
                    news = null, news_problem = null
                """).params(name, url, branch, commit, json.writeValueAsString(leftOut)).update();
        db.sql("delete from own_skills where source = ?").param(name).update();
        for (Copy skill : skills) {
            db.sql("insert into own_skills (source, name, description, url, tokens, tokens_in_use, files)"
                    + " values (?, ?, ?, ?, ?, ?, ?)")
                    .params(name, skill.name(), skill.description(), skill.url(), skill.tokens(), skill.tokensInUse(),
                            json.writeValueAsString(skill.files()))
                    .update();
        }
    }

    /** Does nothing if the source is no longer as it was when its repository was looked at. */
    void setNews(Source about, News news, String problem) {
        db.sql("update skill_sources set news = ?, news_problem = ? where name = ? and url = ? and branch = ? and git_commit = ?")
                .params(news == null ? null : json.writeValueAsString(news), problem, about.name(), about.url(), about.branch(),
                        about.gitCommit())
                .update();
    }

    /** The files of every skill of a source, by the skill's name with the source. */
    Map<String, Map<String, String>> texts(String source) {
        Map<String, Map<String, String>> found = new TreeMap<>();
        db.sql("select name, files from own_skills where source = ?").param(source).query(row -> {
            found.put(source + Skills.OF_SOURCE + row.getString("name"),
                    json.readValue(row.getString("files"), new TypeReference<Map<String, String>>() {}));
        });
        return found;
    }

    boolean delete(String name) {
        return db.sql("delete from skill_sources where name = ?").param(name).update() > 0;
    }

    @Override
    public List<Skills.Skill> skills() {
        return db.sql("select source, name, description, url, tokens, tokens_in_use from own_skills order by source, name")
                .query((row, number) -> new Skills.Skill(row.getString("source") + Skills.OF_SOURCE + row.getString("name"),
                        "Your own: " + row.getString("source"), row.getString("description"), null, row.getString("source"),
                        row.getString("url"), "", row.getInt("tokens"), row.getInt("tokens_in_use")))
                .list();
    }

    @Override
    public Map<String, byte[]> files(String source, String name) {
        String files = db.sql("select files from own_skills where source = ? and name = ?").params(source, name)
                .query(String.class).optional().orElseThrow(() -> Skills.unknown(source + Skills.OF_SOURCE + name));
        Map<String, byte[]> found = new TreeMap<>();
        json.readValue(files, new TypeReference<Map<String, String>>() {})
                .forEach((file, text) -> found.put(file, text.getBytes(StandardCharsets.UTF_8)));
        return found;
    }

    @Override
    public Skills.Origin origin(String source) {
        Source found = find(source).orElseThrow(() -> new BadRequestException("There is no skill source '" + source + "'"));
        return new Skills.Origin(found.url(), found.gitCommit());
    }

    /** The skills of a source that are ticked somewhere, also those that it no longer has. */
    List<Tick> ticks(String source) {
        return db.sql("""
                select place, skill from (
                    select 'the workspace ' || name as place, unnest(string_to_array(skills, ',')) as skill from workspaces
                    union all
                    select 'the configuration ' || name, unnest(string_to_array(skills, ',')) from configurations) as ticks
                 where starts_with(skill, ?) order by skill, place
                """).param(source + Skills.OF_SOURCE)
                .query((row, number) -> new Tick(row.getString("place"), row.getString("skill"))).list();
    }
}
