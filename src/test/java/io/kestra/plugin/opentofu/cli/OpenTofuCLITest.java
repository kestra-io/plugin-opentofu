package io.kestra.plugin.opentofu.cli;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.executions.LogEntry;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTaskException;
import io.kestra.core.queues.QueueFactoryInterface;
import io.kestra.core.queues.QueueInterface;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;
import io.kestra.core.utils.TestsUtils;
import io.kestra.plugin.scripts.exec.scripts.models.ScriptOutput;

import jakarta.inject.Inject;
import jakarta.inject.Named;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
class OpenTofuCLITest {

    @Inject
    private RunContextFactory runContextFactory;

    @Inject
    @Named(QueueFactoryInterface.WORKERTASKLOG_NAMED)
    private QueueInterface<LogEntry> logQueue;

    @Test
    void run() throws Exception {
        var runner = OpenTofuCLI.builder()
            .id(IdUtils.create())
            .type(OpenTofuCLI.class.getName())
            .commands(Property.ofValue(List.of("tofu version")))
            .build();

        var runContext = TestsUtils.mockRunContext(runContextFactory, runner, Map.of());

        ScriptOutput output = runner.run(runContext);
        assertThat(output.getExitCode(), is(0));
    }

    @Test
    void envRendering() throws Exception {
        var environmentKey = "MY_KEY";
        var environmentValue = "MY_VALUE";

        var runner = OpenTofuCLI.builder()
            .id(IdUtils.create())
            .type(OpenTofuCLI.class.getName())
            .env(Property.ofValue(Map.of("{{ inputs.environmentKey }}", "{{ inputs.environmentValue }}")))
            .commands(
                Property.ofValue(
                    List.of(
                        "echo \"::{\\\"outputs\\\":{" +
                            "\\\"customEnv\\\":\\\"$" + environmentKey + "\\\"" +
                            "}}::\""
                    )
                )
            )
            .build();

        var runContext = TestsUtils.mockRunContext(
            runContextFactory,
            runner,
            Map.of("environmentKey", environmentKey, "environmentValue", environmentValue)
        );

        ScriptOutput output = runner.run(runContext);
        assertThat(output.getExitCode(), is(0));
        assertThat(output.getVars().get("customEnv"), is(environmentValue));
    }

    @Test
    void exposesTypedOutputsAndRedactsSensitiveOnes() throws Exception {
        var logs = new CopyOnWriteArrayList<LogEntry>();
        TestsUtils.receive(logQueue, either ->
        {
            if (either.isLeft()) {
                logs.add(either.getLeft());
            }
        });

        // outputs.sh parses the layout of `tofu output -json`, the pinned tag shows whether a failure comes from a change in latest
        for (var image : List.of("ghcr.io/opentofu/opentofu", "ghcr.io/opentofu/opentofu:1.6.0")) {
            var task = task("tofu init -input=false", "tofu apply -auto-approve -input=false -no-color", "tofu output -raw name")
                .containerImage(Property.ofValue(image))
                .inputFiles(Map.of("main.tf", """
                    output "name" { value = "kestra" }
                    output "ips" { value = ["10.0.0.1", "10.0.0.2"] }
                    output "tags" { value = { env = "prod", sizes = [1, 2] } }
                    output "large" { value = join(",", [for i in range(1000) : "0123456789012345678901234567890123456789"]) }
                    output "password" {
                      value     = "TOPSECRET1"
                      sensitive = true
                    }
                    output "credentials" {
                      value     = { key = "TOPSECRET2", list = ["TOPSECRET3"] }
                      sensitive = true
                    }
                    """))
                .build();
            var runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

            var output = task.run(runContext);

            assertThat(output.getExitCode(), is(0));
            assertThat(output.getOutputs().get("name"), is("kestra"));
            assertThat(output.getOutputs().get("ips"), is(List.of("10.0.0.1", "10.0.0.2")));
            assertThat(output.getOutputs().get("tags"), is(Map.of("env", "prod", "sizes", List.of(1, 2))));
            assertThat(((String) output.getOutputs().get("large")).split(",").length, is(1000));
            assertThat(output.getOutputs().get("password"), is("(sensitive value)"));
            assertThat(output.getOutputs().get("credentials"), is("(sensitive value)"));
            assertThat(output.getVars(), is(anEmptyMap()));
            assertThat(String.valueOf(output.getOutputs()), not(containsString("TOPSECRET")));

            // logged after the outputs are printed, so a leak would already be in the queue
            runContext.logger().info("done-marker {}", image);
            TestsUtils.awaitLog(logs, log -> log.getMessage().contains("done-marker %s".formatted(image)));
        }

        assertThat(logs.stream().map(LogEntry::getMessage).toList().toString(), not(containsString("TOPSECRET")));
    }

    @Test
    void exposesOutputsWhenCommandsChangeTheShellState() throws Exception {
        var task = task("cd sub", "out=plan.txt", "tofu init -input=false", "tofu apply -auto-approve -input=false")
            .inputFiles(Map.of("sub/main.tf", "output \"name\" { value = \"kestra\" }"))
            .build();

        var output = task.run(TestsUtils.mockRunContext(runContextFactory, task, Map.of()));

        assertThat(output.getOutputs().get("name"), is("kestra"));
    }

    @Test
    void returnsEmptyOutputsWithoutState() throws Exception {
        var task = task("tofu version").build();

        var output = task.run(TestsUtils.mockRunContext(runContextFactory, task, Map.of()));

        assertThat(output.getExitCode(), is(0));
        assertThat(output.getOutputs(), is(anEmptyMap()));
    }

    @Test
    void leavesCustomInterpretersUnchanged() throws Exception {
        var task = task("echo '::{\"outputs\":{\"argumentCount\":'$#'}}::'")
            .interpreter(Property.ofValue(List.of("/bin/sh", "-e", "-c")))
            .build();

        var output = task.run(TestsUtils.mockRunContext(runContextFactory, task, Map.of()));

        assertThat(output.getVars(), is(Map.of("argumentCount", 0)));
        assertThat(output.getOutputs(), is(anEmptyMap()));
    }

    @Test
    void doesNotLeakOutputsInAnUnexpectedLayout() throws Exception {
        // shell functions defined by the commands shadow the binary, so the layout is under our control
        for (var json : List.of(
            "{\"s\":{\"sensitive\":true,\"type\":\"string\",\"value\":\"TOPSECRET\"}}",
            "{\n    \"s\": {\n        \"sensitive\": true,\n        \"type\": \"string\",\n        \"value\": \"TOPSECRET\"\n    }\n}"
        )) {
            var task = task("tofu() { printf '%%b' '%s'; }".formatted(json)).build();

            var output = task.run(TestsUtils.mockRunContext(runContextFactory, task, Map.of()));

            assertThat(output.getExitCode(), is(0));
            assertThat(output.getOutputs(), is(anEmptyMap()));
        }
    }

    @Test
    void failsWhenTheLastCommandFailsWithoutFailFast() throws Exception {
        var task = task("tofu version", "tofu thiscommanddoesnotexist")
            .failFast(Property.ofValue(false))
            .build();
        var runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        assertThrows(RunnableTaskException.class, () -> task.run(runContext));
    }

    private static OpenTofuCLI.OpenTofuCLIBuilder<?, ?> task(String... commands) {
        return OpenTofuCLI.builder()
            .id(IdUtils.create())
            .type(OpenTofuCLI.class.getName())
            .commands(Property.ofValue(List.of(commands)));
    }
}
