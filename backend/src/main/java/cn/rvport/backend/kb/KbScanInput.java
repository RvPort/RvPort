package cn.rvport.backend.kb;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@com.fasterxml.jackson.annotation.JsonIgnoreProperties("sourceBaseline")
public record KbScanInput(
        UUID projectId,
        UUID scanRunId,
        UUID sourceRevisionId,
        String ruleVersion,
        String language,
        String sourceArch,
        String targetArch,
        Map<String, Object> scanScope,
        List<String> excludePaths,
        KbExecutionContext executionContext,
        String schemaVersion
) {
    public KbScanInput {
        schemaVersion = checkedVersion(schemaVersion == null ? "2.0" : schemaVersion);
    }

    static String checkedVersion(String version) {
        if (!"2.0".equals(version) && !"3.0".equals(version)) {
            throw new IllegalArgumentException("KB_SCAN_SCHEMA_VERSION_INVALID");
        }
        return version;
    }

    public KbScanInput(UUID projectId, UUID scanRunId, UUID sourceRevisionId, String ruleVersion,
            String language, String sourceArch, String targetArch, Map<String, Object> scanScope,
            List<String> excludePaths, KbExecutionContext executionContext) {
        this(projectId, scanRunId, sourceRevisionId, ruleVersion, language, sourceArch, targetArch,
                scanScope, excludePaths, executionContext, "2.0");
    }

    public KbScanInput(UUID projectId, UUID scanRunId, UUID sourceRevisionId, String ruleVersion,
            String language, String targetArch, Map<String, Object> scanScope, List<String> excludePaths) {
        this(projectId, scanRunId, sourceRevisionId, ruleVersion, language, null, targetArch, scanScope, excludePaths, null);
    }

    public KbScanInput(UUID projectId, UUID scanRunId, UUID sourceRevisionId, String ruleVersion,
            String language, String targetArch, Map<String, Object> scanScope, List<String> excludePaths,
            KbExecutionContext executionContext) {
        this(projectId, scanRunId, sourceRevisionId, ruleVersion, language, null, targetArch, scanScope, excludePaths, executionContext);
    }

    public KbScanInput(UUID projectId, UUID scanRunId, UUID sourceRevisionId, String ruleVersion,
            String language, String sourceArch, String targetArch, Map<String, Object> scanScope, List<String> excludePaths) {
        this(projectId, scanRunId, sourceRevisionId, ruleVersion, language, sourceArch, targetArch, scanScope, excludePaths, null);
    }
}
