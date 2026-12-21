package io.kestra.plugin.opentofu.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.JacksonMapper;
import io.kestra.plugin.scripts.exec.AbstractExecScript;
import io.kestra.plugin.scripts.exec.scripts.models.DockerOptions;
import io.kestra.plugin.scripts.exec.scripts.models.ScriptOutput;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.*;
import lombok.experimental.SuperBuilder;
import io.kestra.core.models.annotations.PluginProperty;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Run OpenTofu CLI commands in Docker",
    description = """
        Executes OpenTofu commands inside the task runner container. Defaults to the `ghcr.io/opentofu/opentofu` image. For production use, configure a remote state backend such as S3, GCS, or Terraform Cloud.
        Set `fetchOutputs: true` to expose the OpenTofu outputs as `{{ outputs.<task>.outputs.<name> }}` after the commands succeed.
        """
)
@Plugin(
    examples = {
        @Example(
            title = "Initialize OpenTofu, then create and apply the plan",
            full = true,
            code = """
                id: git_opentofu
                namespace: company.team

                tasks:
                  - id: working_dir
                    type: io.kestra.plugin.core.flow.WorkingDirectory
                    tasks:
                      - id: clone_repository
                        type: io.kestra.plugin.git.Clone
                        url: https://github.com/your-org/your-repo
                        branch: main

                      - id: opentofu
                        type: io.kestra.plugin.opentofu.cli.OpenTofuCLI
                        beforeCommands:
                          - tofu init
                        inputFiles:
                          terraform.tfvars: |
                            username = "cicd"
                            password = "{{ secret('CI_CD_PASSWORD') }}"
                            hostname = "https://demo.kestra.io"
                        outputFiles:
                          - "*.txt"
                        commands:
                          - tofu plan 2>&1 | tee plan_output.txt
                          - tofu apply -auto-approve 2>&1 | tee apply_output.txt
                        env:
                          AWS_ACCESS_KEY_ID: "{{ secret('AWS_ACCESS_KEY_ID') }}"
                          AWS_SECRET_ACCESS_KEY: "{{ secret('AWS_SECRET_ACCESS_KEY') }}"
                          AWS_DEFAULT_REGION: "{{ secret('AWS_DEFAULT_REGION') }}"
                """
        ),
        @Example(
            title = "Apply a configuration, then use an OpenTofu output in a later task",
            full = true,
            code = """
                id: opentofu_outputs
                namespace: company.team

                tasks:
                  - id: opentofu
                    type: io.kestra.plugin.opentofu.cli.OpenTofuCLI
                    fetchOutputs: true
                    inputFiles:
                      main.tf: |
                        output "instance_count" {
                          value = 2
                        }

                        output "instance_ips" {
                          value = ["10.0.0.1", "10.0.0.2"]
                        }
                    beforeCommands:
                      - tofu init -input=false
                    commands:
                      - tofu apply -auto-approve -input=false

                  - id: notify
                    type: io.kestra.plugin.core.log.Log
                    runIf: "{{ outputs.opentofu.outputs.instance_count > 0 }}"
                    message: "First instance: {{ outputs.opentofu.outputs.instance_ips[0] }}"
                """
        ),
        @Example(
            title = "Pin OpenTofu version and run validate then plan",
            full = true,
            code = """
                id: opentofu_plan_only
                namespace: company.team

                tasks:
                  - id: opentofu
                    type: io.kestra.plugin.opentofu.cli.OpenTofuCLI
                    containerImage: ghcr.io/opentofu/opentofu:1.9.0
                    beforeCommands:
                      - tofu init -input=false
                    inputFiles:
                      main.tf: |
                        terraform {
                          required_providers {
                            local = { source = "hashicorp/local" }
                          }
                        }
                        resource "local_file" "example" {
                          content  = "hello"
                          filename = "output.txt"
                        }
                    commands:
                      - tofu validate -no-color
                      - tofu plan -input=false -no-color -out=tfplan
                    env:
                      TF_VAR_region: us-east-1
                    outputFiles:
                      - tfplan
                """
        )
    }
)
public class OpenTofuCLI extends AbstractExecScript implements RunnableTask<OpenTofuCLI.Output> {
    private static final String DEFAULT_IMAGE = "ghcr.io/opentofu/opentofu";
    private static final String OUTPUTS_SCRIPT = "outputs.sh";
    // Must match the key printed by outputs.sh
    private static final String OUTPUTS_KEY = "kestraOpenTofuOutputs";

    @Schema(
        title = "OpenTofu Docker image",
        description = "Defaults to `ghcr.io/opentofu/opentofu`. Pin a specific version tag for reproducible builds, e.g. `ghcr.io/opentofu/opentofu:1.9.0`."
    )
    @Builder.Default
    @PluginProperty(group = "execution")
    protected Property<String> containerImage = Property.ofValue(DEFAULT_IMAGE);

    @Schema(
        title = "Primary OpenTofu CLI commands",
        description = "Main commands run with `/bin/sh -c`, e.g., `tofu plan` or `tofu apply -auto-approve`."
    )
    @NotNull
    @PluginProperty(group = "main")
    protected Property<List<String>> commands;

    @Override
    protected DockerOptions injectDefaults(RunContext runContext, DockerOptions original) throws IllegalVariableEvaluationException {
        var builder = original.toBuilder();
        if (original.getImage() == null) {
            builder.image(runContext.render(this.getContainerImage()).as(String.class).orElse(null));
        }
        return builder.build();
    }

    @Schema(
        title = "Expose the OpenTofu outputs as task outputs",
        description = """
            When `true`, the outputs are read with `tofu output -json` after the commands succeed and returned in `outputs`, with lists and maps kept typed. Sensitive outputs are replaced by `(sensitive value)` inside the container, their value never reaches the logs or the internal storage.
            Outputs are read from the working directory the commands ended in, so a plan-only run returns the last applied values, and commands using `-chdir` return none. This reads the state once more, from the remote backend when one is configured. Needs a POSIX shell `interpreter`, as the default `/bin/sh -c`.
            """
    )
    @Builder.Default
    @PluginProperty(group = "main")
    private Property<Boolean> fetchOutputs = Property.ofValue(false);

    @Override
    public Output run(RunContext runContext) throws Exception {
        var rFetchOutputs = runContext.render(this.fetchOutputs).as(Boolean.class).orElse(false);
        var commandsWrapper = this.commands(runContext)
            .withInterpreter(this.interpreter)
            .withBeforeCommandsWithOptions(true)
            .withCommands(this.commands);

        if (rFetchOutputs) {
            var beforeCommandsWithOutputs = new ArrayList<String>();
            beforeCommandsWithOutputs.add(outputsScript());
            beforeCommandsWithOutputs.addAll(commandsWrapper.renderCommands(runContext, this.beforeCommands));
            // ofValue is not rendered again: the script stays out of Pebble and the user's commands are rendered once
            commandsWrapper = commandsWrapper.withBeforeCommands(Property.ofValue(beforeCommandsWithOutputs));
        } else {
            commandsWrapper = commandsWrapper.withBeforeCommands(this.beforeCommands);
        }

        var scriptOutput = commandsWrapper.run();

        var vars = new HashMap<>(scriptOutput.getVars());
        var outputs = vars.remove(OUTPUTS_KEY);
        if (rFetchOutputs && outputs == null) {
            runContext.logger().warn("OpenTofu outputs could not be read, `outputs` is empty. Add `tofu output` as the last command to see the error.");
        }

        return Output.builder()
            .vars(vars)
            .exitCode(scriptOutput.getExitCode())
            .outputFiles(scriptOutput.getOutputFiles())
            .stdOutLineCount(scriptOutput.getStdOutLineCount())
            .stdErrLineCount(scriptOutput.getStdErrLineCount())
            .taskRunner(scriptOutput.getTaskRunner())
            .outputs(outputs == null ? Map.of() : JacksonMapper.toMap(outputs))
            .build();
    }

    private static String outputsScript() throws IOException {
        try (var script = OpenTofuCLI.class.getResourceAsStream(OUTPUTS_SCRIPT)) {
            return new String(script.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @SuperBuilder
    @Getter
    public static class Output extends ScriptOutput {
        @Schema(
            title = "The OpenTofu outputs, by name",
            description = """
                Values keep their OpenTofu type (string, number, boolean, list, map). Sensitive outputs are replaced by `(sensitive value)`.
                Only outputs OpenTofu marks sensitive are redacted: declare a variable fed from `secret()` with `sensitive = true`, or mark the output `sensitive`, so its value is not stored in clear.
                Empty unless `fetchOutputs` is `true`, or if there is no OpenTofu state in the directory the commands ended in.
                """
        )
        @NotNull
        private final Map<String, Object> outputs;
    }
}
