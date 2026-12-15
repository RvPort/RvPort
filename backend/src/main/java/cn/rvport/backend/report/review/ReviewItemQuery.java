package cn.rvport.backend.report.review;

import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.common.web.PageResponse;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;

public record ReviewItemQuery(Integer page,Integer pageSize,Long draftVersion,String reviewState,String origin,
        String sourceType,String findingKind,String riskLevel,String fileKey,String keyword,String sortBy,String sortOrder,
        String enhancement) {
    public ReviewItemQuery(Integer page,Integer pageSize,Long draftVersion,String reviewState,String origin,
            String sourceType,String findingKind,String riskLevel,String fileKey,String keyword,String sortBy,String sortOrder) {
        this(page,pageSize,draftVersion,reviewState,origin,sourceType,findingKind,riskLevel,fileKey,keyword,sortBy,sortOrder,null);
    }
    public PageResponse<Map<String,Object>> apply(List<Map<String,Object>> values) {
        return filteredPage(values).page();
    }

    public record Result(PageResponse<Map<String,Object>> page, Map<String,Long> summary) { }

    public void validate() {
        int number=page==null?1:page, size=pageSize==null?50:pageSize;
        if(number<1 || size<1 || size>200 || keyword!=null && keyword.trim().length()>256
                || enhancement!=null && !List.of("PROPOSED","REMOVE","ADJUST","INSERT").contains(enhancement)
                || sortOrder!=null && !List.of("asc","desc").contains(sortOrder)
                || sortBy!=null && !List.of("createdAt","path","line","riskLevel","reviewState","title").contains(sortBy)) throw invalid();
    }

    public Result filteredPage(List<Map<String,Object>> values) {
        int number=page==null?1:page, size=pageSize==null?50:pageSize;
        String order=sortOrder==null?"asc":sortOrder;
        String field=sortBy==null?"createdAt":sortBy;
        validate();
        Comparator<Map<String,Object>> comparator=comparator(field);
        if(order.equals("desc")) comparator=comparator.reversed();
        var filtered=values.stream().filter(this::matches).sorted(comparator.thenComparing(v->String.valueOf(v.get("id")))).toList();
        long offset=(long)(number-1)*size;
        var items=filtered.stream().skip(offset).limit(size).toList();
        var counts = filtered.stream().collect(java.util.stream.Collectors.groupingBy(
                item -> text(item.get("reviewState")), java.util.stream.Collectors.counting()));
        var summary = Map.of("total", (long) filtered.size(),
                "pendingReviewCount", counts.getOrDefault("PENDING_REVIEW", 0L),
                "toFixCount", counts.getOrDefault("TO_FIX", 0L),
                "excludedCount", counts.getOrDefault("EXCLUDED", 0L),
                "manualCount", filtered.stream().filter(item -> "MANUAL".equals(item.get("origin"))).count());
        return new Result(PageResponse.of(items,number,size,filtered.size()), summary);
    }
    private boolean matches(Map<String,Object> item) {
        for(var entry:Map.of("reviewState",text(reviewState),"origin",text(origin),"sourceType",text(sourceType),
                "findingKind",text(findingKind),"riskLevel",text(riskLevel),"fileKey",text(fileKey)).entrySet()) {
            if(!entry.getValue().isEmpty() && !entry.getValue().equals(text(value(item,entry.getKey())))) return false;
        }
        if(enhancement!=null && !enhancement.isEmpty()) {
            Object suggestion=value(item,"enhancement");
            if(!(suggestion instanceof Map<?,?> s)) return false; // 无建议的条目不命中任何增强过滤
            String verdict=String.valueOf(s.get("verdict")), state=String.valueOf(s.get("state"));
            if(enhancement.equals("PROPOSED") && !"PROPOSED".equals(state)) return false;
            if(!enhancement.equals("PROPOSED") && (!enhancement.equals(verdict) || !"PROPOSED".equals(state))) return false;
        }
        if(keyword==null || keyword.isBlank()) return true;
        String search=keyword.trim().toLowerCase(Locale.ROOT);
        return ReviewDisplayTextExtractor.text(item).anyMatch(value->value.toLowerCase(Locale.ROOT).contains(search));
    }
    private Comparator<Map<String,Object>> comparator(String field) {
        if(field.equals("line")) return Comparator.comparingLong(v->v.get("startLine") instanceof Number n?n.longValue():Long.MAX_VALUE);
        if(field.equals("riskLevel")) return Comparator.comparingInt(v->RISK_RANK.getOrDefault(text(value(v,"riskLevel")),6));
        String key=field.equals("path")?"relativePath":field;
        return Comparator.comparing(v->text(v.get(key)));
    }
    /** riskLevel → 排序权重（静态映射替代 String-switch：避免编译器 hashCode 分支拉低覆盖率，行为一致）。 */
    private static final Map<String,Integer> RISK_RANK=Map.of(
            "CRITICAL",0,"HIGH",1,"MEDIUM",2,"LOW",3,"INFO",4,"COMMENT",5);
    private Object value(Map<String,Object> item,String key) {
        if(item.containsKey(key)) return item.get(key);
        if(item.get("originalSnapshot") instanceof Map<?,?> original) return original.get(key);
        return null;
    }
    private static String text(Object value) { return value==null?"":value.toString(); }
    private static ApiException invalid() { return new ApiException(HttpStatus.BAD_REQUEST,"REPORT_REQUEST_INVALID","分页或排序参数不正确"); }
}
