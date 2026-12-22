package cn.rvport.backend.kb.runtime;

import cn.rvport.backend.artifact.StoredArtifactOwnerType;
import cn.rvport.backend.artifact.StoredArtifactResource;
import cn.rvport.backend.artifact.StoredArtifactService;
import cn.rvport.backend.artifact.StoredArtifactView;
import cn.rvport.backend.archive.ArchiveCandidateRegistrar;
import cn.rvport.backend.buildvalidation.BuildValidationArtifacts;
import cn.rvport.backend.buildvalidation.BuildValidationRepository;
import cn.rvport.backend.buildvalidation.BuildValidationRunView;
import cn.rvport.backend.config.RvPortProperties;
import cn.rvport.backend.common.path.ServerPathGuard;
import cn.rvport.backend.kb.KbFindingInput;
import cn.rvport.backend.kb.KbEvidenceRows;
import cn.rvport.backend.kb.KbWriteBatch;
import cn.rvport.backend.kb.KbScanArtifact;
import cn.rvport.backend.kb.KbScanArtifactType;
import cn.rvport.backend.kb.KbScanInput;
import cn.rvport.backend.kb.KbScanRepository;
import cn.rvport.backend.kb.KbScanView;
import cn.rvport.backend.kb.KbScannerResult;
import cn.rvport.backend.project.runtime.ProjectRuntimeEnvironmentRepository;
import cn.rvport.backend.project.runtime.ProjectRuntimeEnvironmentView;
import cn.rvport.backend.source.SourceRepository;
import cn.rvport.backend.source.SourceRevisionView;
import cn.rvport.backend.task.TaskErrorCode;
import cn.rvport.backend.task.TaskExecutionException;
import cn.rvport.backend.task.TaskLogType;
import cn.rvport.backend.task.TaskStatus;
import cn.rvport.backend.task.ToolRunRepository;
import cn.rvport.backend.worker.TaskCancelledException;
import cn.rvport.backend.worker.TaskExecutionContext;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Service;

@Service
public class KbScanRuntimeService {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(KbScanRuntimeService.class);
    @org.springframework.beans.factory.annotation.Autowired
    private cn.rvport.backend.source.baseline.SourceAnalysisFacts sourceFacts;

    private static final String TOOL_NAME = "kb-scanner";
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final KbScanRepository kbScanRepository;
    private final SourceRepository sourceRepository;
    private final ToolRunRepository toolRunRepository;
    private final RvPortProperties properties;
    private final ObjectMapper objectMapper;
    private final StoredArtifactService storedArtifactService;
    private final ArchiveCandidateRegistrar archiveCandidateRegistrar;
    private final BuildValidationRepository buildValidationRepository;
    private final ProjectRuntimeEnvironmentRepository runtimeEnvironmentRepository;
    @org.springframework.beans.factory.annotation.Autowired
    private cn.rvport.backend.kb.KbScanContextService scanContextService;
    @org.springframework.beans.factory.annotation.Autowired
    private cn.rvport.backend.analysis.SourceAnalysisPlanService sourcePlans;

    public KbScanRuntimeService(
            KbScanRepository kbScanRepository,
            SourceRepository sourceRepository,
            ToolRunRepository toolRunRepository,
            RvPortProperties properties,
            ObjectMapper objectMapper,
            StoredArtifactService storedArtifactService,
            ArchiveCandidateRegistrar archiveCandidateRegistrar,
            BuildValidationRepository buildValidationRepository,
            ProjectRuntimeEnvironmentRepository runtimeEnvironmentRepository
    ) {
        this.kbScanRepository = kbScanRepository;
        this.sourceRepository = sourceRepository;
        this.toolRunRepository = toolRunRepository;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.storedArtifactService = storedArtifactService;
        this.archiveCandidateRegistrar = archiveCandidateRegistrar;
        this.buildValidationRepository = buildValidationRepository;
        this.runtimeEnvironmentRepository = runtimeEnvironmentRepository;
    }

    public void scanTask(KbScanInput input, TaskExecutionContext context) {
        if (input.executionContext() == null || input.executionContext().inputPlan() == null) {
            kbScanRepository.findByTaskId(context.task().id()).ifPresent(run -> context.publish(() -> {
                kbScanRepository.markFailed(run.id(), Map.of("reasonCode", "ANALYSIS_INPUT_PLAN_REQUIRED",
                        "resultAvailable", false, "message", "旧任务没有固定输入计划，请重新发起扫描。",
                        "message_en", "This legacy task has no immutable input plan; start a new scan."));
                return null;
            }));
            throw new TaskExecutionException("ANALYSIS_INPUT_PLAN_REQUIRED",
                    "旧任务没有固定输入计划，请重新发起 / Start a new scan with an immutable input plan", null);
        }
        scan(input, context);
    }

    public void scan(KbScanInput input, TaskExecutionContext context) {
        validate(input, context);
        KbScanView run = kbScanRepository.findByTaskId(context.task().id())
                .orElseThrow(() -> new TaskExecutionException(TaskErrorCode.HANDLER_FAILED, "KB 扫描运行记录不存在", null));
        if (run.status() == TaskStatus.SUCCEEDED) return;
        SourceRevisionView sourceRevision = sourceRepository.findById(run.sourceRevisionId())
                .orElseThrow(() -> new TaskExecutionException(TaskErrorCode.HANDLER_FAILED, "源码版本不存在", null));
        UUID toolRunId = null;
        String phase = "PREPARE";
        ProcessResult observedProcess = null;
        Path outputDir = outputDir(run);
        cn.rvport.backend.report.review.ReportSourceMaterializer.Materialized fixedSource = null;
        try {
            context.throwIfCancellationRequested();
            BuildValidationRunView boundBuild;
            try {
                boundBuild = scanContextService.requireExecution(run, input);
            } catch (cn.rvport.backend.workflow.PrerequisiteNotSatisfiedException ex) {
                finishFailed(context, run.id(), null, TaskStatus.FAILED,
                        Map.of("phase", phase, "reasonCode", "KB_SCAN_CONTEXT_INVALID",
                                "message", "KB 扫描执行上下文已失效，请重新构建并扫描",
                                "message_en", "KB scan context is stale; rebuild and scan again"));
                throw new TaskExecutionException(TaskErrorCode.INPUT_INVALID,
                        "KB 扫描执行上下文已失效: " + ex.details().get("prerequisite"), null);
            }
            context.publish(() -> { kbScanRepository.markRunning(run.id()); return null; });
            context.progress(5, "准备 KB 扫描");
            Files.createDirectories(outputDir);
            var plan = run.executionContext() == null ? null : run.executionContext().inputPlan();
            if (plan != null) {
                Path rules = rulesetPath();
                if (!rules.isAbsolute()) rules = scannerRoot().resolve(rules);
                if (!plan.identity().ruleVersion().equals(cn.rvport.backend.analysis.AnalysisDirectoryFingerprint.digest(rules))) {
                    finishFailed(context, run.id(), null, TaskStatus.FAILED, Map.of("phase", phase,
                            "reasonCode", "ANALYSIS_RULES_CHANGED", "resultAvailable", false,
                            "message", "扫描规则已变化，请重新发起", "message_en", "Scan rules changed; start a new scan"));
                    throw new TaskExecutionException("ANALYSIS_RULES_CHANGED", "扫描规则已变化，请重新发起 / Scan rules changed; start a new scan", null);
                }
                fixedSource = sourcePlans.materialize(plan, sourceRevision);
            }
            Path sourceRoot = fixedSource == null ? sourceRoot(sourceRevision) : fixedSource.sourceRoot();
            if (!Files.isDirectory(sourceRoot)) {
                throw diagnosticFailure("KB_SCAN_INPUT_INVALID", phase, context, run, null, null, false);
            }
            var inventoryIdentity = plan == null ? cn.rvport.backend.analysis.AnalysisInputPlan.Identity.of(
                    defaultText(input.language(), defaultLanguage()), defaultText(input.sourceArch(), defaultSourceArch()),
                    defaultText(input.targetArch(), defaultTargetArch()), input.scanScope() == null ? Map.of("mode", "ALL") : input.scanScope(),
                    safeList(input.excludePaths()), "runtime-inventory@1") : plan.identity();
            KbSourceInventory.Inventory inventory = plan != null || "PATHS".equals(inventoryIdentity.scanScope().get("mode"))
                    ? KbSourceInventory.inspect(sourceRoot, inventoryIdentity, 100_000) : null;
            if (inventory != null) safeProcessLog(context, TaskLogType.STDOUT,
                    "KB_SCAN_SCOPE enumeratedFiles=" + inventory.files().size()
                    + " prunedDirectories=" + inventory.scanScope().get("prunedDirectoryCount")
                    + " 排除后代与实际分析数未知 / Excluded descendants and analyzed counts are unknown.\n");

            toolRunId = context.publish(() -> toolRunRepository.create(
                    run.projectId(),
                    run.taskId(),
                    TOOL_NAME,
                    null,
                    "KB 源码扫描",
                    TaskStatus.RUNNING,
                    OffsetDateTime.now()
            ));

            phase = "SCAN";
            context.progress(15, "执行 KB Scanner");
            // 重试不能把上次尝试的残留文件当成本次输出。
            for (String name : List.of("scan-result.json", "scan-report.html", "scan.log")) Files.deleteIfExists(outputDir.resolve(name));
            CompileCommandsContext compileCommands = resolveCompileCommands(boundBuild, run, sourceRoot, outputDir, context);
            var effectivePlan = plan == null ? null : compileCommands.path() == null
                    && plan.inputOrigin() == cn.rvport.backend.analysis.AnalysisInputPlan.InputOrigin.BUILD_ARTIFACTS
                    ? plan.sourceFallback("OPTIONAL_ARTIFACT_UNAVAILABLE") : plan;
            if (effectivePlan != null) context.publish(() -> {
                kbScanRepository.storeEffectivePlan(run.id(), plan, effectivePlan);
                return null;
            });
            ProcessResult rawProcess;
            try {
                rawProcess = runScanner(input, sourceRoot, outputDir, compileCommands.path(),
                        inventory == null ? inventoryIdentity.excludePaths() : inventory.excludedPaths(), context);
            } finally {
                deleteQuietly(compileCommands.path());
            }
            ProcessResult process = rawProcess;
            observedProcess = process;
            safeProcessLog(context, TaskLogType.STDOUT, process.stdout());
            safeProcessLog(context, TaskLogType.STDERR, process.stderr());
            context.throwIfCancellationRequested();
            if (process.timedOut() || process.exitCode() == null || process.exitCode() != 0) {
                throw diagnosticFailure(null, phase, context, run, toolRunId, process, false);
            }

            phase = "IMPORT_RESULT";
            context.progress(75, "导入 KB 扫描结果");
            Path resultFile = outputDir.resolve("scan-result.json");
            Path reportFile = outputDir.resolve("scan-report.html");
            Path logFile = outputDir.resolve("scan.log");
            if (!Files.exists(resultFile)) {
                throw diagnosticFailure("KB_SCAN_RESULT_MISSING", phase, context, run, toolRunId, process, false);
            }
            UUID version=UUID.randomUUID();
            UUID attempt=context.attemptId();
            context.publish(() -> { kbScanRepository.stage(run,version,attempt); return null; });
            var batch=new KbWriteBatch(rows -> {
                context.throwIfCancellationRequested();
                context.publish(() -> { kbScanRepository.append(version,attempt,rows); return null; });
            });
            var output=outputRoot();
            var stream=new KbResultStream(objectMapper,
                    (key,text) -> (String)sanitizeValue(text,key,sourceRoot,output),batch,version)
                    .expected(input.schemaVersion(), sourceRoot);
            KbResultStream.Result imported;
            try {
                imported=stream.read(resultFile,maxOutputBytes(),finding ->
                    mapFindings(run,sourceRoot,new KbScannerResult(input.schemaVersion(),null,null,null,List.of(finding),null)).getFirst(),
                    item -> new KbEvidenceRows(version,item.id(),batch).index(item.ordinal(),item.input(),item.count(),item.hash()));
                if ("3.0".equals(input.schemaVersion())) {
                    context.publish(() -> {
                        kbScanRepository.resolveV3(version, attempt, stream.manifest(), stream.rawDigest());
                        return null;
                    });
                }
                kbScanRepository.validateStorage(version);
            } catch (KbResultStream.Limit ex) {
                throw diagnosticFailure("KB_SCAN_RESULT_TOO_LARGE",phase,context,run,toolRunId,process,false,
                        Map.of("actual",ex.actual,"limit",ex.maximum,"dimension",ex.dimension,
                               "unit",switch (ex.dimension) {
                                   case "DEPTH" -> "levels";
                                   case "REDACTED_REFS" -> "references";
                                   default -> "bytes";
                               },"batch",batch.batches()+1));
            } catch (IOException | IllegalArgumentException | org.springframework.dao.DataIntegrityViolationException invalid) {
                throw diagnosticFailure("KB_SCAN_RESULT_INVALID",phase,context,run,toolRunId,process,false,
                        Map.of("batch",batch.batches()+1));
            }
            var result=imported.header();
            sanitizeTextArtifact(sourceRoot, output, reportFile);
            sanitizeTextArtifact(sourceRoot, output, logFile);
            Map<String, Object> summary = sanitizeMap(
                    safeSummary(result, imported.findings(), compileCommands.summary()), sourceRoot, output);
            summary.put("diagnosticCount",imported.diagnostics());
            summary.put("diagnosticsTruncated",imported.diagnostics()>safeList(result.diagnostics()).size());
            summary.put("importBatches",imported.batches());
            summary.put("occurrenceCount",imported.occurrences());
            if (effectivePlan != null) summary.putAll(cn.rvport.backend.analysis.AnalysisEvidenceSummary.from(effectivePlan));
            if (inventory != null) summary.put("coverage", inventory.coverage());

            List<KbScanArtifact> pending = new ArrayList<>();
            List<StoredArtifactView> artifacts = new ArrayList<>();
            artifacts.add(saveArtifact(context, pending, run, KbScanArtifactType.SCAN_RESULT_JSON, resultFile, Map.of("findingCount", imported.findings(), "schemaVersion", result.schemaVersion())));
            if (Files.exists(reportFile)) {
                artifacts.add(saveArtifact(context, pending, run, KbScanArtifactType.SCAN_REPORT_HTML, reportFile, Map.of("format", "html", "schemaVersion", result.schemaVersion())));
            }
            if (Files.exists(logFile)) {
                artifacts.add(saveArtifact(context, pending, run, KbScanArtifactType.SCAN_LOG, logFile, Map.of("format", "text", "schemaVersion", result.schemaVersion())));
            }

            phase = "PUBLISH";
            UUID completedToolId = toolRunId;
            context.publish(() -> {
            kbScanRepository.publishStorage(version,attempt,imported.findings(),imported.occurrences(),artifacts.getFirst().sha256());
            pending.forEach(kbScanRepository::upsertArtifact);
            if(sourceFacts!=null)sourceFacts.record(context,run.sourceRevisionId(),summary);
            kbScanRepository.markSucceeded(run.id(), summary);
            toolRunRepository.finish(completedToolId, TaskStatus.SUCCEEDED, process.exitCode(), sanitizeMap(Map.of(
                    "durationMs", process.duration().toMillis(),
                    "summary", summary
            ), sourceRoot, outputDir));
            return null;
            });
            try {
                context.publish(() -> { archiveCandidateRegistrar.registerKbScan(run, summary, artifacts); return null; });
                summary.put("archiveCandidate", Map.of("registered", true));
            } catch (cn.rvport.backend.worker.TaskAttemptLostException ex) {
                throw ex;
            } catch (Exception ex) {
                summary.put("archiveCandidate", Map.of("registered", false, "warning", "ARCHIVE_CANDIDATE_REGISTRATION_FAILED"));
                safeProcessLog(context, TaskLogType.STDERR, "KB 归档候选登记失败，继续发布扫描结果");
            }
            // 已提交的成功结果不得因为辅助进度/日志失败而反转为导入失败。
            try { context.progress(95, "KB 扫描结果已导入"); }
            catch (cn.rvport.backend.worker.TaskAttemptLostException lost) { throw lost; }
            catch (RuntimeException unavailable) {
                LOG.warn("KB_SUCCESS_PROGRESS_UNAVAILABLE taskId={} attemptId={}", context.task().id(), context.attemptId());
            }
        } catch (cn.rvport.backend.worker.TaskAttemptLostException ex) {
            throw ex;
        } catch (TaskCancelledException ex) {
            finishFailed(context, run.id(), toolRunId, TaskStatus.CANCELLED, phaseSummary(phase, "KB 扫描任务已取消"));
            throw ex;
        } catch (TaskExecutionException ex) {
            throw ex;
        } catch (Exception ex) {
            context.throwIfCancellationRequested();
            String code = "SCAN".equals(phase) ? "KB_SCAN_START_FAILED" : ("IMPORT_RESULT".equals(phase) || "PUBLISH".equals(phase))
                    ? "KB_SCAN_RESULT_IMPORT_FAILED" : "KB_SCAN_INPUT_INVALID";
            throw diagnosticFailure(code, "SCAN".equals(phase) ? "START" : phase, context, run, toolRunId, observedProcess,
                    ex instanceof org.springframework.dao.TransientDataAccessException);
        } finally {
            if (fixedSource != null) {
                try { fixedSource.close(); } catch (IOException ignored) { /* 不改变已发布结果。 */ }
            }
            }
    }

    private ProcessResult runScanner(KbScanInput input, Path sourceRoot, Path outputDir, Path compileCommandsPath,
            List<String> excludedPaths, TaskExecutionContext context) throws IOException, InterruptedException {
        List<String> command = command(input, sourceRoot, outputDir, compileCommandsPath, excludedPaths);
        if (command.stream().mapToLong(value -> value.getBytes(StandardCharsets.UTF_8).length + 1L).sum() > 65_536)
            throw new IOException("ANALYSIS_SCOPE_ARGUMENT_LIMIT_EXCEEDED");
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(scannerRoot().toFile());
        // 工具尝试应用地址空间限制；这不是 RSS 或容器 OOM 的保证。
        builder.environment().put("KB_SCANNER_MEMORY_LIMIT_MIB", String.valueOf(memoryLimitMib()));
        builder.environment().put("KB_SCANNER_DIAGNOSTIC_ATTEMPT_ID", context.attemptId().toString());
        long started = System.nanoTime();
        Process process = builder.start();
        context.registerLocalProcess(process, Duration.ofSeconds(5));
        var stdout = new KbDiagnosticOutput(process.getInputStream(), context.attemptId(), false, process::isAlive);
        var stderr = new KbDiagnosticOutput(process.getErrorStream(), context.attemptId(), true, process::isAlive);
        Thread out = Thread.ofVirtual().start(stdout);
        Thread err = Thread.ofVirtual().start(stderr);
        boolean finished;
        try {
            finished = process.waitFor(timeoutSeconds(), TimeUnit.SECONDS);
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
        long drainDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        for (Thread thread : List.of(out, err)) {
            long remaining = drainDeadline - System.nanoTime();
            if (remaining > 0) thread.join(Duration.ofNanos(remaining));
        }
        if (out.isAlive()) { stdout.abandon(); out.interrupt(); }
        if (err.isAlive()) { stderr.abandon(); err.interrupt(); }
        return new ProcessResult(process.isAlive() ? null : process.exitValue(), stdout.safeLog(), stderr.safeLog(),
                Duration.ofNanos(System.nanoTime() - started), !finished, stderr.records(), stderr.status(),
                stdout.truncated() || stderr.truncated(), stdout.incomplete() || stderr.incomplete());
    }

    private List<String> command(KbScanInput input, Path sourceRoot, Path outputDir, Path compileCommandsPath, List<String> excludedPaths) {
        List<String> command = new ArrayList<>(splitCommand(pythonCommand()));
        command.add("-m");
        command.add("kb_scanner");
        command.add("scan");
        command.add("--input");
        command.add(sourceRoot.toString());
        command.add("--rules");
        command.add(rulesetPath().toString());
        command.add("--output");
        command.add(outputDir.toString());
        command.add("--format");
        command.add("json,html");
        command.add("--schema-version");
        command.add(input.schemaVersion());
        command.add("--language");
        command.add(defaultText(input.language(), defaultLanguage()));
        command.add("--source-arch");
        command.add(defaultText(input.sourceArch(), defaultSourceArch()));
        command.add("--target-arch");
        command.add(defaultText(input.targetArch(), defaultTargetArch()));
        command.add("--exclude");
        command.add("");
        for (String path : excludedPaths) {
            command.add("--exclude-path");
            command.add(path);
        }
        if (compileCommandsPath != null) {
            command.add("--compile-commands");
            command.add(compileCommandsPath.toString());
        }
        return command;
    }

    private CompileCommandsContext resolveCompileCommands(BuildValidationRunView buildRun, KbScanView run, Path sourceRoot, Path outputDir, TaskExecutionContext context) {
        if (buildRun == null) return CompileCommandsContext.notAvailable("SOURCE_DISCOVERY");
        Map<String, Object> compileDatabase = mapValue(buildRun.buildFacts().get("compileDatabase"));
        if (!Boolean.TRUE.equals(compileDatabase.get("available"))) {
            return withBuild(CompileCommandsContext.notAvailable("COMPILE_DATABASE_NOT_AVAILABLE"), buildRun);
        }
        var requestedPlan = run.executionContext() == null ? null : run.executionContext().inputPlan();
        var bound = requestedPlan == null ? null : requestedPlan.artifacts().stream()
                .filter(a -> BuildValidationArtifacts.COMPILE_COMMANDS_JSON.equals(a.type())).findFirst().orElse(null);
        UUID artifactId = requestedPlan == null ? uuidValue(compileDatabase.get("storedArtifactId")) : bound == null ? null : bound.id();
        if (artifactId == null) {
            return withBuild(CompileCommandsContext.fallback("ARTIFACT_ID_MISSING"), buildRun);
        }
        try {
            StoredArtifactResource resource = storedArtifactService.download(artifactId);
            if (resource.artifact().ownerType() != StoredArtifactOwnerType.BUILD_VALIDATION
                    || !resource.artifact().ownerId().equals(buildRun.id())
                    || !resource.artifact().projectId().equals(run.projectId())
                    || !BuildValidationArtifacts.COMPILE_COMMANDS_JSON.equals(resource.artifact().artifactType())) {
                return withBuild(CompileCommandsContext.fallback("ARTIFACT_OWNER_MISMATCH"), buildRun);
            }
            byte[] content;
            int budget = 50 * 1024 * 1024;
            try (var stream = resource.resource().getInputStream()) { content = stream.readNBytes(budget + 1); }
            if (content.length > budget) return withBuild(CompileCommandsContext.fallback("ARTIFACT_SIZE_LIMIT_EXCEEDED"), buildRun);
            if (bound != null && (!bound.sha256().equals(resource.artifact().sha256()) || !bound.sha256().equals(sha256(content))))
                return withBuild(CompileCommandsContext.fallback("ARTIFACT_HASH_MISMATCH"), buildRun);
            Path compileCommandsPath = outputDir.resolve("compile_commands.input.json").toAbsolutePath().normalize();
            boolean pathRewritten = writeLocalCompileCommands(
                    compileCommandsPath,
                    content,
                    buildRun.workingDirectory(),
                    sourceRoot
            );
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("mode", "USED");
            summary.put("source", "BOUND_SOURCE_BUILD");
            summary.put("buildRunId", buildRun.id());
            summary.put("storedArtifactId", artifactId);
            summary.put("rewritten", pathRewritten);
            putIfNotNull(summary, "sha256", compileDatabase.get("sha256"));
            putIfNotNull(summary, "sizeBytes", compileDatabase.get("sizeBytes"));
            putIfNotNull(summary, "commandCount", compileDatabase.get("commandCount"));
            summary.put("buildScope", buildRun.buildScope().name());
            context.log(TaskLogType.STDOUT, "RVPORT_OBSERVATION kbCompileCommands mode=USED" + System.lineSeparator());
            return new CompileCommandsContext(compileCommandsPath, summary);
        } catch (Exception ex) {
            context.log(TaskLogType.STDERR, "RVPORT_OBSERVATION_WARNING kbCompileCommandsUnavailable reason=ARTIFACT_DOWNLOAD_FAILED" + System.lineSeparator());
            return withBuild(CompileCommandsContext.fallback("ARTIFACT_DOWNLOAD_FAILED"), buildRun);
        }
    }

    private CompileCommandsContext withBuild(CompileCommandsContext commands, BuildValidationRunView build) {
        Map<String, Object> summary = new LinkedHashMap<>(commands.summary());
        summary.put("buildRunId", build.id());
        summary.put("source", "BOUND_SOURCE_BUILD");
        return new CompileCommandsContext(commands.path(), summary);
    }

    private boolean writeLocalCompileCommands(
            Path outputPath,
            byte[] content,
            String remoteSourceRoot,
            Path localSourceRoot
    ) throws IOException {
        JsonNode database = objectMapper.readTree(content);
        if (database == null || !database.isArray()) throw new IOException("Invalid compile database");
        for (JsonNode entry : database) {
            if (!entry.isObject() || !entry.path("file").isTextual() || entry.path("file").asText().isBlank()
                    || !(entry.path("command").isTextual() && !entry.path("command").asText().isBlank()
                        || entry.path("arguments").isArray() && !entry.path("arguments").isEmpty())) {
                throw new IOException("Invalid compile database entry");
            }
        }
        if (blankToNull(remoteSourceRoot) == null) {
            Files.write(outputPath, content);
            return false;
        }
        String remoteRoot = normalizeRemoteRoot(remoteSourceRoot);
        String localRoot = localSourceRoot.toAbsolutePath().normalize().toString();
        Object payload = objectMapper.readValue(content, Object.class);
        boolean rewritten = rewriteCompileCommandPaths(payload, remoteRoot, localRoot);
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(outputPath.toFile(), payload);
        return rewritten;
    }

    @SuppressWarnings("unchecked")
    private boolean rewriteCompileCommandPaths(Object value, String remoteRoot, String localRoot) {
        if (value instanceof List<?> list) {
            boolean rewritten = false;
            for (Object item : list) {
                rewritten |= rewriteCompileCommandPaths(item, remoteRoot, localRoot);
            }
            return rewritten;
        }
        if (!(value instanceof Map<?, ?> rawMap)) {
            return false;
        }
        Map<String, Object> map = (Map<String, Object>) rawMap;
        boolean rewritten = false;
        rewritten |= rewriteStringField(map, "directory", remoteRoot, localRoot);
        rewritten |= rewriteStringField(map, "file", remoteRoot, localRoot);
        rewritten |= rewriteStringField(map, "command", remoteRoot, localRoot);
        Object arguments = map.get("arguments");
        if (arguments instanceof List<?> list) {
            for (int index = 0; index < list.size(); index++) {
                Object item = list.get(index);
                if (item instanceof String text) {
                    String mapped = mapRemotePath(text, remoteRoot, localRoot);
                    if (!mapped.equals(text)) {
                        ((List<Object>) list).set(index, mapped);
                        rewritten = true;
                    }
                }
            }
        }
        return rewritten;
    }

    private boolean rewriteStringField(Map<String, Object> map, String field, String remoteRoot, String localRoot) {
        Object value = map.get(field);
        if (!(value instanceof String text)) {
            return false;
        }
        String mapped = mapRemotePath(text, remoteRoot, localRoot);
        if (mapped.equals(text)) {
            return false;
        }
        map.put(field, mapped);
        return true;
    }

    private String mapRemotePath(String text, String remoteRoot, String localRoot) {
        if (text.equals(remoteRoot)) {
            return localRoot;
        }
        String prefix = remoteRoot + "/";
        if (!text.startsWith(prefix)) {
            return text;
        }
        Path mapped = Path.of(localRoot).resolve(text.substring(prefix.length())).normalize();
        return mapped.toString();
    }

    private String normalizeRemoteRoot(String remoteSourceRoot) {
        String normalized = remoteSourceRoot.trim().replace('\\', '/');
        while (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private List<KbFindingInput> mapFindings(KbScanView run, Path sourceRoot, KbScannerResult result) {
        return safeList(result.findings()).stream()
                .filter(Objects::nonNull)
                .map(finding -> {
                    KbScannerResult.Fact fact = finding.fact();
                    KbScannerResult.Conclusion conclusion = finding.conclusion();
                    KbScannerResult.Location location = primaryLocation(finding);
                    String filePath = relativePath(sourceRoot, location == null ? null : location.file());
                    Integer lineStart = line(location == null || location.span() == null ? null : location.span().start());
                    Integer lineEnd = line(location == null || location.span() == null ? null : location.span().end());
                    if (lineStart != null && lineEnd != null && lineEnd < lineStart) {
                        lineEnd = lineStart;
                    }
                    String category = defaultText(conclusion == null ? null : conclusion.findingType(), defaultText(fact == null ? null : fact.kind(), "issue"));
                    Map<String, Object> evidence = evidence(finding, sourceRoot, result.schemaVersion());
                    String ruleId = defaultText(finding.id(), "UNKNOWN");
                    return new KbFindingInput(
                            run.projectId(),
                            run.id(),
                            run.sourceRevisionId(),
                            ruleId,
                            category,
                            normalizeSeverity(conclusion == null ? null : conclusion.severity()),
                            defaultText(conclusion == null ? null : conclusion.title(), "KB Scanner Finding"),
                            conclusion == null ? null : conclusion.reason(),
                            filePath,
                            lineStart,
                            lineEnd,
                            blankToNull(fact == null ? null : fact.symbol()),
                            evidence,
                            conclusion == null ? null : conclusion.suggestion(),
                            fingerprint(run.id(), ruleId, filePath, lineStart == null ? 0 : lineStart, fact == null ? null : fact.symbol())
                    );
                })
                .toList();
    }

    private Map<String, Object> evidence(KbScannerResult.Finding finding, Path sourceRoot, String schemaVersion) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("schemaVersion", schemaVersion);
        evidence.put("finding", objectMapper.convertValue(finding, MAP_TYPE));
        putIfNotNull(evidence, "scannerFindingId", finding.id());
        KbScannerResult.Fact fact = finding.fact();
        KbScannerResult.Conclusion conclusion = finding.conclusion();
        if (fact != null) {
            putIfNotNull(evidence, "factKind", fact.kind());
            putIfNotNull(evidence, "symbol", fact.symbol());
            putIfNotNull(evidence, "matchedText", fact.matchedText());
        }
        if (conclusion != null) {
            putIfNotNull(evidence, "confidence", conclusion.confidence());
            putIfNotNull(evidence, "findingType", conclusion.findingType());
            putIfNotNull(evidence, "actionable", conclusion.actionable());
            putIfNotNull(evidence, "blocking", conclusion.blocking());
            putIfNotNull(evidence, "archReachability", conclusion.archReachability());
            putIfNotNull(evidence, "conclusionStatus", conclusion.status());
        }
        putIfNotNull(evidence, "primaryOccurrenceId", finding.primaryOccurrenceId());
        putIfNotNull(evidence, "occurrenceCount", finding.occurrences() == null ? null : finding.occurrences().size());
        return sanitizeEvidence(evidence, sourceRoot);
    }

    private KbScannerResult.Location primaryLocation(KbScannerResult.Finding finding) {
        if (finding == null) {
            return null;
        }
        if (finding.fact() != null && finding.fact().primaryLocation() != null) {
            return finding.fact().primaryLocation();
        }
        for (KbScannerResult.Occurrence occurrence : safeList(finding.occurrences())) {
            if (occurrence != null && occurrence.location() != null) {
                return occurrence.location();
            }
        }
        return null;
    }

    private Integer line(KbScannerResult.Position position) {
        if (position == null || position.line() == null) {
            return null;
        }
        return Math.max(1, position.line());
    }

    private Map<String, Object> sanitizeEvidence(Map<String, Object> evidence, Path sourceRoot) {
        Map<String, Object> sanitized = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : evidence.entrySet()) {
            sanitized.put(entry.getKey(), sanitizeValue(entry.getValue(), entry.getKey(), sourceRoot, outputRoot()));
        }
        return sanitized;
    }

    @SuppressWarnings("unchecked")
    private Object sanitizeValue(Object value, String fieldName, Path sourceRoot, Path outputRoot) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sanitized = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String childField = String.valueOf(entry.getKey());
                sanitized.put(childField, sanitizeValue(entry.getValue(), childField, sourceRoot, outputRoot));
            }
            return sanitized;
        }
        if (value instanceof List<?> list) {
            return list.stream().map(item -> sanitizeValue(item, fieldName, sourceRoot, outputRoot)).toList();
        }
        if (value instanceof String text) {
            return isPathField(fieldName)
                    ? sanitizeStructuredPath(text, sourceRoot, outputRoot)
                    : sanitizeKnownRootText(text, sourceRoot, outputRoot);
        }
        return value;
    }

    private boolean isPathField(String fieldName) {
        if (fieldName == null) {
            return false;
        }
        String normalized = fieldName.replaceAll("[^A-Za-z0-9]", "").toLowerCase();
        return normalized.equals("file") || normalized.equals("directory") || normalized.equals("cwd")
                || normalized.endsWith("path") || normalized.endsWith("paths") || normalized.endsWith("root");
    }

    private String sanitizeStructuredPath(String text, Path sourceRoot, Path outputRoot) {
        String sanitized = sanitizeKnownRootText(text, sourceRoot, outputRoot);
        String normalized = sanitized.replace('\\', '/');
        if (containsParentSegment(normalized)) {
            return "<server-path-redacted>";
        }
        return ServerPathGuard.redactPathText(sanitized, List.of(), "<server-path-redacted>");
    }

    private boolean containsParentSegment(String value) {
        for (String segment : value.split("/", -1)) {
            if ("..".equals(segment)) {
                return true;
            }
        }
        return false;
    }

    private String sanitizeKnownRootText(String text, Path sourceRoot, Path outputRoot) {
        String sanitized = ServerPathGuard.redactKnownPathRoots(text, List.of(sourceRoot), "<source-root>");
        return ServerPathGuard.redactKnownPathRoots(sanitized, List.of(outputRoot), "<kb-output-root>");
    }

    private String sanitizePathText(String text, Path sourceRoot, Path outputRoot) {
        if (text == null || text.isBlank()) {
            return text;
        }
        String sanitized = ServerPathGuard.redactPathText(text, sourceRoot, "<source-root>");
        return ServerPathGuard.redactPathText(sanitized, outputRoot, "<kb-output-root>");
    }

    private Map<String, Object> sanitizeMap(Map<String, Object> value, Path sourceRoot, Path outputRoot) {
        @SuppressWarnings("unchecked")
        Map<String, Object> sanitized = (Map<String, Object>) sanitizeValue(value, null, sourceRoot, outputRoot);
        return sanitized;
    }

    private JsonNode sanitizeJsonNode(JsonNode node, String fieldName, Path sourceRoot, Path outputDir) {
        if (node == null || node.isNull()) {
            return node;
        }
        if (node.isObject()) {
            ObjectNode sanitized = objectMapper.createObjectNode();
            node.fields().forEachRemaining(entry -> sanitized.set(
                    entry.getKey(), sanitizeJsonNode(entry.getValue(), entry.getKey(), sourceRoot, outputDir)));
            return sanitized;
        }
        if (node.isArray()) {
            ArrayNode sanitized = objectMapper.createArrayNode();
            node.forEach(item -> sanitized.add(sanitizeJsonNode(item, fieldName, sourceRoot, outputDir)));
            return sanitized;
        }
        if (node.isTextual()) {
            String text = node.textValue();
            return TextNode.valueOf(isPathField(fieldName)
                    ? sanitizeStructuredPath(text, sourceRoot, outputDir)
                    : sanitizeKnownRootText(text, sourceRoot, outputDir));
        }
        return node.deepCopy();
    }

    private void sanitizeTextArtifact(Path sourceRoot, Path outputDir, Path file) throws IOException {
        if (!Files.exists(file)) {
            return;
        }
        String content = Files.readString(file, StandardCharsets.UTF_8);
        Files.writeString(file, sanitizeKnownRootText(content, sourceRoot, outputDir), StandardCharsets.UTF_8);
    }

    private Map<String, Object> safeSummary(KbScannerResult result, int findingCount, Map<String, Object> compileCommands) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("schemaVersion", result.schemaVersion());
        summary.put("tool", result.scan() == null || result.scan().tool() == null ? Map.of() : result.scan().tool());
        summary.put("scan", result.scan() == null ? Map.of() : objectMapper.convertValue(result.scan(), MAP_TYPE));
        summary.put("findingCount", findingCount);
        summary.put("summary", result.summary() == null ? Map.of() : result.summary());
        summary.put("resultAvailable", true);
        summary.put("analysisComplete", result.summary() != null && "complete".equals(result.summary().get("status")));
        summary.put("analysisStatus", result.summary() == null ? "UNKNOWN" : result.summary().getOrDefault("status", "UNKNOWN"));
        summary.put("diagnosticCount", result.diagnostics() == null ? 0 : result.diagnostics().size());
        summary.put("diagnostics", result.diagnostics() == null ? List.of() : result.diagnostics());
        summary.put("compileCommands", compileCommands == null ? CompileCommandsContext.notAvailable("NOT_RESOLVED").summary() : compileCommands);
        return summary;
    }

    private StoredArtifactView saveArtifact(TaskExecutionContext context, List<KbScanArtifact> pending, KbScanView run, KbScanArtifactType type, Path path, Map<String, Object> summary) throws IOException {
        StoredArtifactView storedArtifact = storedArtifactService.storeFile(
                run.projectId(),
                run.taskId(),
                StoredArtifactOwnerType.KB_SCAN,
                run.id(),
                type.name(),
                path,
                contentType(type),
                summary,
                extension(type), context
        );
        KbScanArtifact artifact = new KbScanArtifact(
                run.projectId(),
                run.taskId(),
                run.id(),
                type,
                (String)summary.get("schemaVersion"),
                storedArtifact.sha256(),
                Files.size(path),
                path.toAbsolutePath().normalize().toString(),
                storedArtifact.id(),
                summary
        );
        pending.add(artifact);
        return storedArtifact;
    }

    private String contentType(KbScanArtifactType type) {
        return switch (type) {
            case SCAN_RESULT_JSON -> "application/json";
            case SCAN_REPORT_HTML -> "text/html";
            case SCAN_LOG -> "text/plain";
        };
    }

    private String extension(KbScanArtifactType type) {
        return switch (type) {
            case SCAN_RESULT_JSON -> "json";
            case SCAN_REPORT_HTML -> "html";
            case SCAN_LOG -> "log";
        };
    }

    private void finishFailed(TaskExecutionContext context, UUID runId, UUID toolId, TaskStatus status, Map<String, Object> summary) {
        context.publish(() -> {
            if (status == TaskStatus.CANCELLED) kbScanRepository.markCancelled(runId, summary);
            else kbScanRepository.markFailed(runId, summary);
            if (toolId != null) toolRunRepository.finish(toolId, status,
                    summary.get("exitCode") instanceof Number value ? value.intValue() : null, summary);
            return null;
        });
    }

    private void safeProcessLog(TaskExecutionContext context, TaskLogType type, String message) {
        try { context.log(type, message); }
        catch (cn.rvport.backend.worker.TaskAttemptLostException lost) { throw lost; }
        catch (RuntimeException unavailable) {
            LOG.warn("KB_PROCESS_LOG_UNAVAILABLE taskId={} attemptId={}", context.task().id(), context.attemptId());
        }
    }

    private KbScanFailure diagnosticFailure(String code, String phase, TaskExecutionContext context, KbScanView run,
            UUID tool, ProcessResult process, boolean retryable) {
        return diagnosticFailure(code,phase,context,run,tool,process,retryable,Map.of());
    }

    private KbScanFailure diagnosticFailure(String code, String phase, TaskExecutionContext context, KbScanView run,
            UUID tool, ProcessResult process, boolean retryable, Map<String,Object> facts) {
        KbScanFailure failure = KbScanFailure.create(code, phase, context, run, tool,
                process == null ? null : process.exitCode(), process != null && process.timedOut(),
                process == null ? 0 : process.duration().toMillis(), memoryLimitMib(), timeoutSeconds(),
                process == null ? List.of() : process.diagnostics(), process == null ? "UNAVAILABLE" : process.diagnosticStatus(),
                process != null && process.truncated(), process == null || process.incomplete(), retryable);
        failure.addFacts(facts);
        var details = failure.diagnostics();
        var summary = new LinkedHashMap<String, Object>(details);
        summary.put("failureDiagnostics", details);
        try {
            finishFailed(context, run.id(), tool, TaskStatus.FAILED, summary);
        } catch (cn.rvport.backend.worker.TaskAttemptLostException lost) { throw lost; }
        catch (RuntimeException unavailable) {
            failure.persistenceIncomplete();
            details.put("diagnosticPersistence", "PARTIAL");
            LOG.warn("KB_DIAGNOSTIC_PERSISTENCE_FAILED taskId={} attemptId={} reasonCode={}",
                    context.task().id(), context.attemptId(), failure.errorCode());
        }
        try { context.log(TaskLogType.STDERR, "KB_SCAN_DIAGNOSTIC " + objectMapper.writeValueAsString(details) + "\n"); }
        catch (cn.rvport.backend.worker.TaskAttemptLostException lost) { throw lost; }
        catch (IOException | RuntimeException unavailable) {
            LOG.warn("KB_DIAGNOSTIC_LOG_UNAVAILABLE taskId={} attemptId={} reasonCode={}",
                    context.task().id(), context.attemptId(), failure.errorCode());
        }
        return failure;
    }

    private void validate(KbScanInput input, TaskExecutionContext context) {
        if (input == null || input.projectId() == null || !input.projectId().equals(context.task().projectId())) {
            throw new TaskExecutionException(TaskErrorCode.INPUT_INVALID, "KB 扫描任务输入非法", null);
        }
    }

    private Path sourceRoot(SourceRevisionView sourceRevision) {
        if (sourceRevision.workingCopyPath() == null || sourceRevision.workingCopyPath().isBlank()) {
            throw new TaskExecutionException(TaskErrorCode.HANDLER_FAILED, "源码工作副本不存在", null);
        }
        return Path.of(sourceRevision.workingCopyPath()).toAbsolutePath().normalize();
    }

    private Path outputDir(KbScanView run) {
        return outputRoot()
                .resolve(run.projectId().toString())
                .resolve(run.taskId().toString())
                .resolve(run.id().toString())
                .toAbsolutePath()
                .normalize();
    }

    private Path outputRoot() {
        String configured = properties.kbScan() == null ? null : properties.kbScan().outputDir();
        return resolvePath(defaultText(configured, "./backend/runtime/kb-scans"));
    }

    private Path scannerRoot() {
        String configured = properties.kbScan() == null ? null : properties.kbScan().scannerRoot();
        return resolvePath(defaultText(configured, "./tools/kb-scanner"));
    }

    private Path rulesetPath() {
        String configured = properties.kbScan() == null ? null : properties.kbScan().rulesetPath();
        Path path = Path.of(defaultText(configured, "rulesets/riscv-porting"));
        return path.isAbsolute() ? path.normalize() : path.normalize();
    }

    private Path resolvePath(String value) {
        Path configured = Path.of(value);
        Path path = configured.toAbsolutePath().normalize();
        if (configured.isAbsolute()) {
            return path;
        }
        if (Files.exists(path)) {
            return path;
        }
        Path parentRelative = Path.of("..", value).toAbsolutePath().normalize();
        return Files.exists(parentRelative) ? parentRelative : path;
    }

    private String pythonCommand() {
        return properties.kbScan() == null ? "python" : defaultText(properties.kbScan().pythonCommand(), "python");
    }

    private String defaultLanguage() {
        return properties.kbScan() == null ? "c,cpp" : defaultText(properties.kbScan().language(), "c,cpp");
    }

    private String defaultTargetArch() {
        return properties.kbScan() == null ? "riscv64" : defaultText(properties.kbScan().targetArch(), "riscv64");
    }

    private String defaultSourceArch() {
        return properties.kbScan() == null ? "x86" : defaultText(properties.kbScan().sourceArch(), "x86");
    }

    private int timeoutSeconds() {
        Integer configured = properties.kbScan() == null ? null : properties.kbScan().timeoutSeconds();
        return configured == null ? 1800 : configured;
    }

    private int memoryLimitMib() {
        Integer configured = properties.kbScan() == null ? null : properties.kbScan().memoryLimitMib();
        return configured == null ? 2048 : configured;
    }

    private long maxOutputBytes() {
        Long configured = properties.kbScan() == null ? null : properties.kbScan().maxOutputBytes();
        return configured == null ? 0L : configured;
    }

    private String relativePath(Path sourceRoot, String file) {
        if (file == null || file.isBlank()) {
            return null;
        }
        try {
            Path raw = Path.of(file);
            Path normalized = raw.isAbsolute() ? raw.normalize() : sourceRoot.resolve(raw).normalize();
            if (normalized.startsWith(sourceRoot)) {
                return sourceRoot.relativize(normalized).toString().replace('\\', '/');
            }
            return raw.getFileName() == null ? null : raw.getFileName().toString();
        } catch (Exception ex) {
            return null;
        }
    }

    private List<String> splitCommand(String command) {
        if (command == null || command.isBlank()) {
            return List.of("python");
        }
        return List.of(command.trim().split("\\s+"));
    }

    private Map<String, Object> phaseSummary(String phase, String message) {
        return Map.of("phase", phase, "error", message);
    }

    private String fingerprint(UUID runId, String ruleId, String filePath, int line, String symbol) {
        return sha256((runId + "|" + defaultText(ruleId, "") + "|" + defaultText(filePath, "") + "|" + line + "|" + defaultText(symbol, ""))
                .getBytes(StandardCharsets.UTF_8));
    }

    private String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private <T> List<T> safeList(List<T> value) {
        return value == null ? List.of() : value;
    }

    private void putIfNotNull(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    private Map<String, Object> mapValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((key, mapValue) -> result.put(String.valueOf(key), mapValue));
            return result;
        }
        return Map.of();
    }

    private UUID uuidValue(Object value) {
        if (value instanceof UUID id) {
            return id;
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return UUID.fromString(text);
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
        return null;
    }

    private void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // 临时 compile database 清理失败不影响扫描结果，输出目录清理由运行时维护流程兜底。
        }
    }

    private String defaultText(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private String normalizeSeverity(String value) {
        return defaultText(value, "info").trim().toLowerCase();
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private record ProcessResult(Integer exitCode, String stdout, String stderr, Duration duration, boolean timedOut,
            List<JsonNode> diagnostics, String diagnosticStatus, boolean truncated, boolean incomplete) {
    }

    private record CompileCommandsContext(Path path, Map<String, Object> summary) {
        static CompileCommandsContext notAvailable(String reason) {
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("mode", "NOT_AVAILABLE");
            summary.put("reason", reason);
            return new CompileCommandsContext(null, summary);
        }

        static CompileCommandsContext fallback(String reason) {
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("mode", "FALLBACK");
            summary.put("reason", reason);
            return new CompileCommandsContext(null, summary);
        }
    }
}
