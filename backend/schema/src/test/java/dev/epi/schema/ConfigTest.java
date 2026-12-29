package dev.epi.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ConfigTest {

    private final EpiConfigParser parser = new EpiConfigParser();

    @Test
    void readsTheFullExample() {
        EpiConfig config = parser.parse("""
                version: 1
                resources: { cpu: 2, memory: 4gb, max_duration: 2h }
                hooks:
                  after_start: ./scripts/seed-db.sh
                workflows:
                  fix-issue:
                    inputs: [issue]
                    steps:
                      - agent: { spec: .epi/specs/fix-issue.md }
                      - agent: { spec: b.md, program: opencode, model: qwen3-coder }
                      - wait: Look at the changes
                      - run: npm test
                        timeout: 90s
                    keep: { branch: "epi/*", files: [report/] }
                requests:
                  ai: true
                  network: [registry.npmjs.org]
                  secrets:
                    - { name: STRIPE_TEST_KEY, host: api.stripe.com }
                """);

        assertThat(config.resources())
                .isEqualTo(new EpiConfig.Resources(2, 4L << 30, Duration.ofHours(2)));
        EpiConfig.Workflow workflow = config.workflows().get("fix-issue");
        assertThat(workflow.inputs()).containsExactly("issue");
        assertThat(workflow.steps()).containsExactly(
                new EpiConfig.Step(null, new EpiConfig.Agent(".epi/specs/fix-issue.md", EpiConfig.Program.CLAUDE, null), null, null),
                new EpiConfig.Step(null, new EpiConfig.Agent("b.md", EpiConfig.Program.OPENCODE, "qwen3-coder"), null, null),
                new EpiConfig.Step(null, null, "Look at the changes", null),
                new EpiConfig.Step("npm test", null, null, Duration.ofSeconds(90)));
        assertThat(workflow.keep().files()).containsExactly("report/");
        assertThat(config.requests().secrets()).containsExactly(new EpiConfig.Secret("STRIPE_TEST_KEY", "api.stripe.com"));
        assertThat(config.requests().describe()).containsExactly(
                "reach registry.npmjs.org",
                "use the AI, paid with your key",
                "use the secret STRIPE_TEST_KEY with api.stripe.com");
    }

    @Test
    void readsTheHooksOfAWorkspace() {
        EpiConfig config = parser.parse("""
                version: 1
                hooks: { pre_init: a, pre_configure: b, after_start: c, before_collect: d, pre_destroy: e }
                workflows: { t: { steps: [ { run: make } ] } }
                """);
        assertThat(config.hooks()).isEqualTo(new EpiConfig.Hooks("a", "b", "c", "d", "e"));
    }

    @Test
    void fillsInDefaults() {
        EpiConfig config = parser.parse("{version: 1, workflows: {test: {steps: [{run: make}]}}}");
        assertThat(config.resources()).isEqualTo(new EpiConfig.Resources(1, 2L << 30, Duration.ofHours(1)));
        assertThat(config.requests().network()).isEmpty();
        assertThat(config.workflows().get("test").keep().files()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {workflows: {t: {steps: [{run: a}]}}}                                          | version
            {version: 2, workflows: {t: {steps: [{run: a}]}}}                              | /version
            {version: 1, workflows: {}}                                                    | /workflows
            {version: 1, workflow: {}, workflows: {t: {steps: [{run: a}]}}}                | workflow
            {version: 1, workflows: {t: {steps: []}}}                                      | /workflows/t/steps
            {version: 1, workflows: {t: {steps: [{timeout: 5m}]}}}                         | exactly one of
            {version: 1, workflows: {t: {steps: [{run: a, agent: {spec: b}}]}}}            | exactly one of
            {version: 1, requests: {ai: true}, workflows: {t: {steps: [{agent: {spec: b, program: vim}}]}}} | program
            {version: 1, workflows: {t: {steps: [{agent: {spec: b}}]}}}                    | needs 'ai: true'
            {version: 1, workflows: {t: {steps: [{run: a}], keep: {files: [../x]}}}}       | inside the project
            {version: 1, workflows: {t: {steps: [{run: a}], keep: {files: [/etc]}}}}       | inside the project
            {version: 1, resources: {memory: lots}, workflows: {t: {steps: [{run: a}]}}}   | /resources/memory
            {version: 1, requests: {network: ['*']}, workflows: {t: {steps: [{run: a}]}}}  | /requests/network/0
            {version: 1, version: 1, workflows: {t: {steps: [{run: a}]}}}                  | not valid YAML
            {version: 1                                                                    | not valid YAML
            hello                                                                          | not a set of keys
            """)
    void explainsWhatIsWrong(String yaml, String expected) {
        assertThatThrownBy(() -> parser.parse(yaml))
                .isInstanceOf(InvalidConfigException.class)
                .hasMessageContaining(expected);
    }

    @Test
    void readsTheImageFromADevContainerWithComments() {
        DevContainer container = DevContainer.parse("""
                {
                  // the base image
                  "image": "node:22",
                  "privileged": false,
                  "postCreateCommand": "npm ci",
                }
                """);
        assertThat(container.image()).isEqualTo("node:22");
        assertThat(container.setup())
                .containsExactly(new DevContainer.Setup("postCreateCommand", List.of("/bin/sh", "-c", "npm ci")));
        assertThat(container.warnings()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "\"privileged\": true", "\"capAdd\": [\"SYS_ADMIN\"]", "\"securityOpt\": [\"seccomp=unconfined\"]",
        "\"mounts\": [\"source=/,target=/host,type=bind\"]", "\"runArgs\": [\"--network=host\"]",
        "\"initializeCommand\": \"rm -rf ~\""})
    void refusesSettingsThatWeakenIsolation(String setting) {
        assertThatThrownBy(() -> DevContainer.parse("{\"image\": \"node:22\", " + setting + "}"))
                .isInstanceOf(InvalidConfigException.class)
                .hasMessageContaining("not allowed");
    }

    @Test
    void readsABuildAndEveryFormOfSetupCommand() {
        DevContainer container = DevContainer.parse("""
                {
                  "build": { "dockerfile": "Dockerfile", "context": "..", "args": { "VERSION": "22" } },
                  "containerEnv": { "MODE": "test", "HOST": "${localEnv:HOME}" },
                  "postCreateCommand": { "a": ["npm", "ci"], "b": "make" },
                  "onCreateCommand": "first"
                }
                """);
        assertThat(container.build())
                .isEqualTo(new DevContainer.Build(".devcontainer/Dockerfile", "", null, Map.of("VERSION", "22")));
        assertThat(container.environment()).containsExactly(Map.entry("MODE", "test"));
        assertThat(container.warnings()).singleElement().asString().contains("HOST");
        assertThat(container.setup()).extracting(DevContainer.Setup::name)
                .containsExactly("onCreateCommand", "postCreateCommand a", "postCreateCommand b");
        assertThat(container.setup().get(1).command()).containsExactly("npm", "ci");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {}                                                             | exactly one of
            {"image": "a", "build": {}}                                    | exactly one of
            {"image": "a", "overrideFeatureInstallOrder": []}              | not supported
            {"image": "a", "features": []}                                 | must be an object
            {"image": "a b"}                                               | not an image's name
            {"build": {"context": "../.."}}                                | inside the project
            {"build": {"dockerfile": "../Dockerfile"}}                     | inside 'build.context'
            {"build": {"options": ["--network=host"]}}                     | not allowed
            {"image": "a", "postCreateCommand": 5}                         | a text or a list
            """)
    void refusesADevContainerThatItCantUse(String json, String expected) {
        assertThatThrownBy(() -> DevContainer.parse(json)).hasMessageContaining(expected);
    }
}
