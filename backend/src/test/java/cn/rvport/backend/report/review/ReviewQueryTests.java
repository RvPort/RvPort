package cn.rvport.backend.report.review;

import static org.assertj.core.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class ReviewQueryTests {
    final UUID report=UUID.randomUUID();
    ReviewItemQuery query(String field,String order,String keyword) {
        return new ReviewItemQuery(2,10,null,"TO_FIX","SCANNER","KB_FINDING","API","HIGH","file",keyword,field,order);
    }
    @Test void sqlBindsEveryFilterAndLiteralKeywordAndKeepsAscendingTieBreak() {
        var sql=ReviewQuerySql.from(report,query("line","desc"," %_\\中文İ "));
        assertThat(sql.where()).contains("i.review_state=?","i.origin=?","i.source_type=?","p.finding_kind=?","p.risk_level=?","i.file_key=?","strpos(segment,?)");
        assertThat(sql.where()).doesNotContain("HIGH","%_","like");
        assertThat(sql.order()).isEqualTo("coalesce(i.start_line::bigint,9223372036854775807) desc,i.id asc");
        assertThat(sql.pageBindings()).containsExactly(report,"TO_FIX","SCANNER","KB_FINDING","API","HIGH","file","%_\\中文i̇",10,10L);
        var columns=Map.of("path","p.path_order","title","p.title_order","riskLevel","p.risk_rank","reviewState","p.state_order","createdAt","p.created_order");
        columns.forEach((field,column)->assertThat(ReviewQuerySql.from(report,query(field,"asc",null)).order()).isEqualTo(column+" asc,i.id asc"));
        var empty=new ReviewItemQuery(null,null,null,"",null,null,"","",null,"\u2003",null,null);
        var defaults=ReviewQuerySql.from(report,empty);
        assertThat(defaults.where()).isEqualTo("i.report_id=?");
        assertThat(defaults.pageBindings()).containsExactly(report,50,0L);
        assertThat(ReviewQuerySql.from(report,new ReviewItemQuery(Integer.MAX_VALUE,200,null,null,null,null,null,null,null,"",null,null)).pageBindings())
                .containsExactly(report,200,429496729200L);
        assertThatThrownBy(()->ReviewQuerySql.from(report,query("title;drop table reports","asc",null))).isInstanceOf(cn.rvport.backend.common.error.ApiException.class);
    }
    @Test void projectionPreservesPublicSegmentBoundariesAndJavaOrdering() {
        var item=new HashMap<String,Object>();item.put("title","First");item.put("titleEn","Second");
        item.put("originalSnapshot",Map.of("riskLevel","HIGH","findingKind","API","description","BODY","hiddenId","secret"));
        item.put("displayEvidence",List.of(Map.of("message","证据","messageEn","EVIDENCE")));
        item.put("displayEvidenceOrigin","SNAPSHOT");item.put("exclusionReason","Exclude");
        var p=ReviewQueryProjection.from(item);
        assertThat(p.segments()).contains("first","second","body","证据","evidence","exclude").doesNotContain("secret","firstsecond");
        assertThat(p.risk()).isEqualTo("HIGH");assertThat(p.kind()).isEqualTo("API");assertThat(p.rank()).isEqualTo(1);
        assertThat(p.evidence()).isEqualTo(item.get("displayEvidence"));assertThat(p.evidenceOrigin()).isEqualTo("SNAPSHOT");
        assertThat(p.path()).isEmpty();assertThat(p.created()).isEmpty();assertThat(p.state()).isEmpty();
        item.put("riskLevel",null);item.put("findingKind","ROOT");
        assertThat(ReviewQueryProjection.from(item).rank()).isEqualTo(6);assertThat(ReviewQueryProjection.from(item).kind()).isEqualTo("ROOT");
        assertThat(ReviewQueryProjection.value(Map.of(),"absent")).isNull();
        assertThat(ReviewQueryProjection.value(Map.of("originalSnapshot","wrong"),"absent")).isNull();
        var risks=List.of("CRITICAL","HIGH","MEDIUM","LOW","INFO","COMMENT","UNKNOWN");
        for(int i=0;i<risks.size();i++) assertThat(ReviewQueryProjection.rank(risks.get(i))).isEqualTo(i);
        var texts=new ArrayList<>(List.of("","Z","a","中文","😀","\uE000"));
        var expected=texts.stream().sorted().toList();
        texts.sort((a,b)->Arrays.compareUnsigned(ReviewQueryProjection.key(a),ReviewQueryProjection.key(b)));
        assertThat(texts).isEqualTo(expected);
        for(String keyword:List.of("body","证据","Exclude","firstsecond","secret","%","_","\\")) {
            var q=new ReviewItemQuery(1,10,null,null,null,null,null,null,null,keyword,null,null);
            boolean indexed=Arrays.stream(ReviewQueryProjection.from(item).segments()).anyMatch(s->s.contains(keyword.toLowerCase(Locale.ROOT)));
            assertThat(indexed).isEqualTo(q.apply(List.of(item)).total()>0);
        }
    }
    @Test void countsFollowFileIdentityAndDirectoryPathWithoutReadingBodies() {
        var counts=new ReportFileCounts(List.of(
            Map.of("fileKey","a","relativePath","src/sub/a.c","reviewState","TO_FIX","count",3L),
            Map.of("fileKey","a","relativePath","src/sub/a.c","reviewState","PENDING_REVIEW","count",2L),
            Map.of("fileKey","b","relativePath","src/b.c","reviewState","EXCLUDED","count",1L),
            Map.of("fileKey","root","relativePath","a.c","reviewState","other","count",1L),
            Map.of("count",0L)));
        assertThat(counts.forNode(true,"src","unused")).containsEntry("findingCount",6L).containsEntry("pendingReviewCount",2L).containsEntry("toFixCount",3L).containsEntry("excludedCount",1L);
        assertThat(counts.forNode(true,"src/sub","unused")).containsEntry("findingCount",5L);
        assertThat(counts.forNode(false,"unrelated","a")).containsEntry("findingCount",5L);
        assertThat(counts.forNode(false,"src/zero.c","zero")).containsEntry("findingCount",0L);
    }

    @Test void sqlBindsEnhancementPredicateVariants() {
        var proposed=ReviewQuerySql.from(report,new ReviewItemQuery(null,null,null,null,null,null,null,null,null,null,null,null,"PROPOSED"));
        assertThat(proposed.where()).contains("exists(select 1 from report_enhancement_suggestions","state='PROPOSED'");
        assertThat(proposed.bindings()).doesNotContain("PROPOSED");
        var verdict=ReviewQuerySql.from(report,new ReviewItemQuery(null,null,null,null,null,null,null,null,null,null,null,null,"REMOVE"));
        assertThat(verdict.where()).contains("e.verdict=?");
        assertThat(verdict.bindings()).contains("REMOVE");
        var none=ReviewQuerySql.from(report,new ReviewItemQuery(null,null,null,null,null,null,null,null,null,null,null,null,null));
        assertThat(none.where()).doesNotContain("report_enhancement_suggestions");
        // 非法枚举被 validate 拒绝
        assertThatThrownBy(()->ReviewQuerySql.from(report,new ReviewItemQuery(null,null,null,null,null,null,null,null,null,null,null,null,"KEEP")))
                .isInstanceOf(cn.rvport.backend.common.error.ApiException.class);
    }
}
