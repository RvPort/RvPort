package cn.rvport.backend.ai.migration.executor;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ExecutorContainerCommandFactoryTests {
    @Test void reportHasOnlyOneWritableMount() {
        var root=Path.of("/work");
        var env=Map.of("REPORT_REVIEW","false");
        var isolation=ExecutorIsolationProperties.defaults();
        var args=ExecutorContainerCommandFactory.runCommand("img","name",root,root,env,Map.of(),isolation,null,null,true);
        assertThat(args.stream().filter(s->s.startsWith("type=bind")).toList()).containsExactly(
                "type=bind,source=/work/input,target=/app/input,readonly",
                "type=bind,source=/work/baseline,target=/app/baseline,readonly",
                "type=bind,source=/work/source,target=/app/source,readonly",
                "type=bind,source=/work/output,target=/app/output",
                "type=bind,source=/work/.prompt.txt,target=/app/.prompt.txt,readonly");
        for (boolean output:List.of(true,false)) {
            org.assertj.core.api.Assertions.assertThatThrownBy(()->ExecutorContainerCommandFactory.runCommand(
                    "img","name",root,root,env,Map.of(),isolation,output?root:null,output?null:root,true))
                    .hasMessage("REPORT_SOURCE_PATH_UNSAFE");
        }
        assertThat(ExecutorContainerCommandFactory.runCommand("img","name",root,root,Map.of("REPORT_REVIEW","true"),Map.of()))
                .contains("type=bind,source=/work/source,target=/app/source");
    }

    private static final UUID TASK = UUID.fromString("11111111-2222-3333-4444-555555555555");
    private static final String SKILL_DIR = "/root/.pi/agent/skills";

    @Test
    void runCommandIncludesAllContractElements() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("API_KEY", "secret-value");
        env.put("MODEL", "demo-model");
        env.put("AI_MIGRATION_PROMPT_FILE", "/app/.prompt.txt");

        List<String> command = ExecutorContainerCommandFactory.runCommand(
                "rvport-ai-executor:local",
                ExecutorContainerCommandFactory.containerName(TASK),
                Path.of("/tmp/ws"),
                env,
                Map.of());

        assertThat(command).startsWith("docker", "run", "--rm", "--network", "bridge");
        assertThat(String.join(" ", command))
                .contains("--name rvport-executor-11111111-2222-3333-4444-555555555555")
                .contains("source=/tmp/ws/source,target=/app/source")
                .contains("--cap-drop ALL --security-opt no-new-privileges")
                .contains("--memory 2048m --cpus 2.0 --pids-limit 256")
                .contains("-e API_KEY=secret-value")
                .contains("-e MODEL=demo-model")
                .contains("-e http_proxy=")
                .contains("-e https_proxy=")
                .endsWith("rvport-ai-executor:local");
        // 镜像名必须是最后一个元素（容器命令无额外参数）
        assertThat(command.get(command.size() - 1)).isEqualTo("rvport-ai-executor:local");
    }

    @Test
    void mountsNoSkillVolumeForBundledSkills() {
        // 技能不再经 named volume 装载：命令里不得出现技能目录的 bind mount，
        // 否则会用卷里的（可能过期的）技能盖住镜像内置的技能。
        Map<String, String> env = Map.of("K", "v");
        List<String> direct = ExecutorContainerCommandFactory.runCommand("img", "c1", Path.of("/w"), env, Map.of());
        List<String> withHost = ExecutorContainerCommandFactory.runCommand("img", "c1", Path.of("/w"), Path.of("/host/w"),
                env, Map.of());

        assertThat(direct).noneMatch(e -> e.contains(SKILL_DIR));
        assertThat(withHost).noneMatch(e -> e.contains(SKILL_DIR));
        assertThat(withHost.stream().filter("--mount"::equals).count()).isEqualTo(5L);
        assertThat(withHost).contains("type=bind,source=/host/w/input,target=/app/input,readonly",
                "type=bind,source=/host/w/baseline,target=/app/baseline,readonly",
                "type=bind,source=/host/w/.prompt.txt,target=/app/.prompt.txt,readonly",
                "type=bind,source=/host/w/source,target=/app/source",
                "type=bind,source=/host/w/output,target=/app/output");
        assertThat(withHost).noneMatch(e -> e.contains(".git") || e.contains("docker.sock"));
    }

    @Test
    void explicitlyClearsAllProxyKeys() {
        List<String> command = ExecutorContainerCommandFactory.runCommand(
                "img", "c1", Path.of("/w"), Map.of(), null);
        String joined = String.join(" ", command);
        for (String key : List.of("http_proxy", "https_proxy", "HTTP_PROXY", "HTTPS_PROXY", "no_proxy", "NO_PROXY")) {
            assertThat(joined).contains("-e " + key + "=");
        }
    }

    @Test
    void buildsKillAndRemoveCommandsInExpectedShape() {
        assertThat(ExecutorContainerCommandFactory.killCommand("c1"))
                .containsExactly("docker", "kill", "c1");
        assertThat(ExecutorContainerCommandFactory.removeCommand("c1"))
                .containsExactly("docker", "rm", "-f", "c1");
    }

    @Test
    void fallsBackToDefaultsAndDefendsAgainstInvalidValues() {
        var props = new ExecutorContainerProperties(null, null);
        assertThat(props.image()).isEqualTo("rvport-ai-executor:local");
        assertThat(props.dockerTimeout()).isEqualTo(Duration.ofHours(2));

        var negative = new ExecutorContainerProperties("", Duration.ZERO);
        assertThat(negative.image()).isEqualTo("rvport-ai-executor:local");
        assertThat(negative.dockerTimeout()).isEqualTo(Duration.ofHours(2));

        var negativeTimeout = new ExecutorContainerProperties(null, Duration.ofSeconds(-5));
        assertThat(negativeTimeout.dockerTimeout()).isEqualTo(Duration.ofHours(2));

        var explicit = new ExecutorContainerProperties("custom:1", Duration.ofMinutes(30));
        assertThat(explicit.image()).isEqualTo("custom:1");
        assertThat(explicit.dockerTimeout()).isEqualTo(Duration.ofMinutes(30));
    }

    @Test
    void branchesOnNullEnvValueAndProxyVariables() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("EMPTY_VAL", null);
        List<String> command = ExecutorContainerCommandFactory.runCommand(
                "img", "c", Path.of("/w"), env, Map.of("no_proxy", "internal"));
        String joined = String.join(" ", command);
        assertThat(joined).contains("-e EMPTY_VAL=");
        assertThat(joined).contains("-e no_proxy=internal");
    }

    @Test
    void treatsOnlyExitZeroWithoutTimeoutAsSucceeded() {
        var ok = new ExecutorContainerResult(0, false, "o", "e", "o\ne");
        assertThat(ok.succeeded()).isTrue();
        var fail = new ExecutorContainerResult(1, false, "", "", "");
        assertThat(fail.succeeded()).isFalse();
        var timeout = new ExecutorContainerResult(-1, true, "", "", "");
        assertThat(timeout.succeeded()).isFalse();
    }
}
