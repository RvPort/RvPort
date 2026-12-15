package cn.rvport.backend.report.review;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** 只拼接受控列名；所有用户提供的数据均作为绑定参数。 */
record ReviewQuerySql(String where, String order, List<Object> bindings, int page, int size) {
    static ReviewQuerySql from(UUID report, ReviewItemQuery query) {
        query.validate();
        var args=new ArrayList<Object>(); args.add(report);
        var where=new StringBuilder("i.report_id=?");
        String[] columns={"i.review_state","i.origin","i.source_type","p.finding_kind","p.risk_level","i.file_key"};
        String[] values={query.reviewState(),query.origin(),query.sourceType(),query.findingKind(),query.riskLevel(),query.fileKey()};
        for(int n=0;n<columns.length;n++) if(values[n]!=null && !values[n].isEmpty()) {
            where.append(" and ").append(columns[n]).append("=?");args.add(values[n]);
        }
        if(query.enhancement()!=null && !query.enhancement().isEmpty()) {
            if(query.enhancement().equals("PROPOSED")) {
                where.append(" and exists(select 1 from report_enhancement_suggestions e where e.report_id=i.report_id and e.item_id=i.id and e.state='PROPOSED')");
            } else {
                where.append(" and exists(select 1 from report_enhancement_suggestions e where e.report_id=i.report_id and e.item_id=i.id and e.state='PROPOSED' and e.verdict=?)");
                args.add(query.enhancement());
            }
        }
        if(query.keyword()!=null && !query.keyword().isBlank()) {
            where.append(" and exists(select 1 from unnest(p.search_segments) segment where strpos(segment,?)>0)");
            args.add(query.keyword().trim().toLowerCase(Locale.ROOT));
        }
        String field=switch(query.sortBy()==null?"createdAt":query.sortBy()) {
            case "path"->"p.path_order";case "title"->"p.title_order";case "line"->"coalesce(i.start_line::bigint,9223372036854775807)";
            case "riskLevel"->"p.risk_rank";case "reviewState"->"p.state_order";default->"p.created_order";
        };
        return new ReviewQuerySql(where.toString(),field+("desc".equals(query.sortOrder())?" desc":" asc")+",i.id asc",
                args,query.page()==null?1:query.page(),query.pageSize()==null?50:query.pageSize());
    }
    Object[] pageBindings() {
        var result=new ArrayList<>(bindings);result.add(size);result.add((long)(page-1)*size);return result.toArray();
    }
}
