package cn.rvport.backend.source.submodule;

import java.util.Map;
public final class GitDiagnosticJson {
    private GitDiagnosticJson() { }
    public static String encode(Map<String, Object> details) {
        try { return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(details); }
        catch (com.fasterxml.jackson.core.JsonProcessingException failure) { throw new IllegalArgumentException("SOURCE_DIAGNOSTIC_INVALID", failure); }
    }
}
