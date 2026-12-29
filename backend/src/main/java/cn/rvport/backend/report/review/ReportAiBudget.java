package cn.rvport.backend.report.review;

/** 执行资源配额；所有尺寸均为实际 UTF-8 字节，不是模型 token 估算。 */
@org.springframework.boot.context.properties.ConfigurationProperties("rvport.report-ai-review")
public record ReportAiBudget(
        @org.springframework.boot.context.properties.bind.DefaultValue("32") int maxBatchItems,
        @org.springframework.boot.context.properties.bind.DefaultValue("65536") int maxIndexPageBytes,
        @org.springframework.boot.context.properties.bind.DefaultValue("65536") int maxReadBytes,
        @org.springframework.boot.context.properties.bind.DefaultValue("10000") int maxTotalItems,
        @org.springframework.boot.context.properties.bind.DefaultValue("1073741824") long maxWorkspaceBytes,
        @org.springframework.boot.context.properties.bind.DefaultValue("268435456") long maxBatchOutputBytes,
        @org.springframework.boot.context.properties.bind.DefaultValue("7200") long maxActiveSeconds,
        @org.springframework.boot.context.properties.bind.DefaultValue("true") boolean batchingEnabled,
        @org.springframework.boot.context.properties.bind.DefaultValue("1048576") long maxBatchInputBytes) {
    public static final String PROTOCOL="report-ai-review.v2", READER="report-evidence-reader.v1";
    public static ReportAiBudget defaults() {
        return new ReportAiBudget(32,65536,65536,10000,1L<<30,256L<<20,7200,true,1L<<20);
    }
    public ReportAiBudget {
        if(maxBatchItems<1 || maxBatchItems>10000 || maxBatchInputBytes<0 || maxTotalItems<1 || maxTotalItems>10000
                || maxIndexPageBytes<4096 || maxIndexPageBytes>65536 || maxReadBytes<4096 || maxReadBytes>65536
                || maxBatchOutputBytes<1
                || maxWorkspaceBytes<=maxBatchOutputBytes || maxWorkspaceBytes>(1L<<30)
                || maxActiveSeconds<1 || maxActiveSeconds>7200)
            throw new IllegalArgumentException("REPORT_AI_BUDGET_INVALID");
    }
}
