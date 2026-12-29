package cn.rvport.backend.ai.migration.executor;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 执行器容器 docker run 命令的纯拼装逻辑（可单测，不触碰 docker）。
 *
 * <p>契约见 add-ai-migration-executor design E2：一次性容器（--rm）、任务唯一命名、
 * 仅挂载固定输入、基准、源码、输出和提示词，运行 Git 与 Docker socket 不进入执行器。
 * 迁移技能随镜像内置，这里不挂载任何技能卷。
 */
public final class ExecutorContainerCommandFactory {

    static final String WORKSPACE_MOUNT_TARGET = "/app";

    private ExecutorContainerCommandFactory() {
    }

    public static List<String> runCommand(
            String image,
            String containerName,
            Path workspace,
            Map<String, String> environment,
            Map<String, String> proxyVariables) {
        return runCommand(image, containerName, workspace, workspace, environment, proxyVariables);
    }

    /**
     * @param workspace       worker 容器内的 workspace 路径（用于命名/日志）
     * @param hostWorkspace   docker daemon 可见的宿主路径（bind mount 左值）；worker 直接跑在宿主时与 workspace 相同
     */
    public static List<String> runCommand(
            String image,
            String containerName,
            Path workspace,
            Path hostWorkspace,
            Map<String, String> environment,
            Map<String, String> proxyVariables) {
        return runCommand(image, containerName, workspace, hostWorkspace, environment, proxyVariables,
                ExecutorIsolationProperties.defaults(), null);
    }

    public static List<String> runCommand(String image, String containerName, Path workspace, Path hostWorkspace,
            Map<String,String> environment, Map<String,String> proxyVariables, ExecutorIsolationProperties isolation) {
        return runCommand(image, containerName, workspace, hostWorkspace, environment, proxyVariables, isolation, null);
    }

    /**
     * @param outputHostPath  /app/output 的 bind 源覆盖（docker daemon 可见的宿主路径）；
     *                        null=默认挂 workspace/output（迁移语义零变化）。
     *                        构建验证传 output/verify 子目录，使容器 /app/output 落在隔离子目录。
     */
    public static List<String> runCommand(String image, String containerName, Path workspace, Path hostWorkspace,
            Map<String,String> environment, Map<String,String> proxyVariables, ExecutorIsolationProperties isolation,
            Path outputHostPath) {
        return runCommand(image, containerName, workspace, hostWorkspace, environment, proxyVariables, isolation,
                outputHostPath, null);
    }

    /**
     * @param inputHostPath  /app/input 的 bind 源覆盖（docker daemon 可见的宿主路径）；
     *                       null=默认挂 workspace/input（迁移语义零变化）。
     *                       构建验证传合成输入目录（迁移后状态 scan_result 副本，修订 1 补遗）。
     */
    public static List<String> runCommand(String image, String containerName, Path workspace, Path hostWorkspace,
            Map<String,String> environment, Map<String,String> proxyVariables, ExecutorIsolationProperties isolation,
            Path outputHostPath, Path inputHostPath) {
        return runCommand(image,containerName,workspace,hostWorkspace,environment,proxyVariables,
                isolation,outputHostPath,inputHostPath,false);
    }

    static List<String> runCommand(String image,String containerName,Path workspace,Path hostWorkspace,
            Map<String,String> environment,Map<String,String> proxyVariables,ExecutorIsolationProperties isolation,
            Path outputHostPath,Path inputHostPath,boolean reportReview) {
        if (reportReview && (inputHostPath!=null || outputHostPath!=null))
            throw new IllegalArgumentException("REPORT_SOURCE_PATH_UNSAFE");
        List<String> command = new ArrayList<>();
        command.add("docker");
        command.add("run");
        command.add("--rm");
        command.add("--network");
        command.add(isolation.network());
        command.addAll(List.of("--cap-drop", "ALL", "--security-opt", "no-new-privileges",
                "--memory", isolation.memoryMiB()+"m", "--cpus", isolation.cpus().toString(),
                "--pids-limit", isolation.pidsLimit().toString(),
                "--label", "rvport.role=ai-executor", "--label", "rvport.executor.name="+containerName,
                "--label", "rvport.executor.network="+isolation.network()));
        command.add("--name");
        command.add(containerName);
        String host = hostWorkspace.toAbsolutePath().normalize().toString();
        if (host.contains(",") || host.contains("\n") || host.contains("\r"))
            throw new IllegalArgumentException("AI_MIGRATION_SOURCE_PATH_UNSAFE");
        // output 的 bind 源可被 outputHostPath 覆盖（构建验证挂 output/verify 子目录）；其余四件固定
        String outputSource = outputHostPath == null
                ? hostWorkspace.toAbsolutePath().normalize().resolve("output").toString()
                : outputHostPath.toAbsolutePath().normalize().toString();
        if (outputSource.contains(",") || outputSource.contains("\n") || outputSource.contains("\r"))
            throw new IllegalArgumentException("AI_MIGRATION_SOURCE_PATH_UNSAFE");
        // input 的 bind 源可被 inputHostPath 覆盖（构建验证挂合成输入目录，修订 1 补遗）；默认 workspace/input
        String inputSource = inputHostPath == null
                ? hostWorkspace.toAbsolutePath().normalize().resolve("input").toString()
                : inputHostPath.toAbsolutePath().normalize().toString();
        if (inputSource.contains(",") || inputSource.contains("\n") || inputSource.contains("\r"))
            throw new IllegalArgumentException("AI_MIGRATION_SOURCE_PATH_UNSAFE");
        for (String part : List.of("input", "baseline", "source", "output", ".prompt.txt")) {
            boolean readOnly = !part.equals("output") && (reportReview || !part.equals("source"));
            command.add("--mount");
            String source;
            if (part.equals("output")) {
                source = outputSource;
            } else if (part.equals("input")) {
                source = inputSource;
            } else {
                source = hostWorkspace.toAbsolutePath().normalize().resolve(part).toString();
            }
            command.add("type=bind,source="+source+",target="+WORKSPACE_MOUNT_TARGET+"/"+part+(readOnly?",readonly":""));
        }
        for (Map.Entry<String, String> entry : environment.entrySet()) {
            command.add("-e");
            command.add(entry.getKey() + "=" + (entry.getValue() == null ? "" : entry.getValue()));
        }
        // 代理置空：覆盖 daemon 注入的 http_proxy/https_proxy（内网直连语义）。
        for (String proxyKey : List.of("http_proxy", "https_proxy", "HTTP_PROXY", "HTTPS_PROXY", "no_proxy",
                "NO_PROXY")) {
            command.add("-e");
            command.add(proxyKey + "=" + (proxyVariables == null ? "" : proxyVariables.getOrDefault(proxyKey, "")));
        }
        command.add(image);
        return List.copyOf(command);
    }

    public static List<String> killCommand(String containerName) {
        return List.of("docker", "kill", containerName);
    }

    public static List<String> removeCommand(String containerName) {
        return List.of("docker", "rm", "-f", containerName);
    }

    public static String containerName(java.util.UUID taskId) {
        return "rvport-executor-" + taskId;
    }
}
