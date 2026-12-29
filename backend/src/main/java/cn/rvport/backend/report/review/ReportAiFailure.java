package cn.rvport.backend.report.review;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/** 服务端可信失败分类；不携带原始源码、模型输出或服务器路径。 */
public final class ReportAiFailure extends IOException {
    private Map<String,Object> diagnostics;
    /** 存活调用面只剩两种（沙箱批处理链的 TIME/SIZE/OUTPUT/RECORD 形态已随该链移除）。 */
    private static final Map<String,String> PHASE=Map.of("VALIDATION","VALIDATE_OUTPUT","CREATE","PLAN");
    private static final Map<String,String> KIND=Map.of("INPUT_INVALID","INPUT_INVALID","COUNT","ITEM_COUNT");
    public ReportAiFailure(String code,String phase,String kind,long actual,long limit,String unit,boolean atLeast) {
        super(code);
        var values=new LinkedHashMap<String,Object>();
        values.put("phase",PHASE.getOrDefault(phase,phase));
        values.put("limitKind",KIND.getOrDefault(kind,kind));
        values.put("actual",actual);values.put("limit",limit);
        values.put("unit",unit.toUpperCase(java.util.Locale.ROOT));values.put("actualRelation",atLeast?"AT_LEAST":"EXACT");values.put("retryable",false);
        values.put("recoveryAction","ADJUST_INPUT_OR_CONFIGURATION");
        values.put("message","复核输入或执行资源不符合限制，请调整输入或配置后重新发起");
        values.put("messageEn","Review input or execution resources exceed the limit; adjust the input or configuration and start a new task");
        diagnostics=Map.copyOf(values);
    }
    ReportAiFailure(String code, Map<String,Object> details) {
        super(code);
        diagnostics=Map.copyOf(details);
    }
    public Map<String,Object> diagnostics() {return diagnostics;}
    public ReportAiFailure context(Map<String,Object> facts) {
        var enriched=new LinkedHashMap<>(diagnostics);enriched.putAll(facts);diagnostics=Map.copyOf(enriched);return this;
    }
    public static ReportAiFailure invalid(String code) {return new ReportAiFailure(code,"VALIDATION","INPUT_INVALID",0,0,"objects",false);}
}
