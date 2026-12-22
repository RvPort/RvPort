package cn.rvport.backend.kb;

import cn.rvport.backend.worker.TaskAttemptLostException;
import java.util.UUID;
import org.jooq.DSLContext;

/** 在暂存版本内以集合连接解析成员。所有查询都以版本为边界。 */
final class KbDictionaryStorage {
    private KbDictionaryStorage() {}

    static void resolve(DSLContext db, UUID version, UUID attempt, String manifest, String input) {
        if (db.execute("""
                update kb_result_versions set schema_version='3.0',source_manifest_sha256=?,input_sha256=?,updated_at=now()
                where id=? and attempt_id=? and state='STAGING'
                """,manifest,input,version,attempt)!=1) throw new TaskAttemptLostException();

        db.execute("""
            update kb_evidence_entities e set value_owner=m.version_id,value_seq=d.seq,local_id=v.local_id,
                owner_id=v.local_id,file_path=v.file_path,line_start=v.line_start,line_end=v.line_end,
                column_start=v.column_start,column_end=v.column_end,kind=v.kind,status=v.status,
                selection_status=v.selection_status,configuration=v.configuration,from_step=v.from_step,to_step=v.to_step
            from kb_members m join kb_definitions d using(version_id,section,ref)
            join kb_evidence_entities v on (v.version_id,v.finding_id,v.seq)=(d.version_id,d.version_id,d.seq)
            where m.version_id=? and (e.version_id,e.finding_id,e.seq)=(m.version_id,m.finding_id,m.seq)
            """,version);

        invalid(db, """
            select 1 from kb_evidence_entities e
            left join kb_version_files f on f.version_id=e.version_id and f.file_path=e.file_path
            where e.version_id=? and ((e.section in ('EDGES','STEPS') and e.value_owner is null)
               or (e.file_path is not null and f.file_path is null)) limit 1
            """,version);
        invalid(db, """
            select 1 from kb_definitions d where d.version_id=? and not exists
            (select 1 from kb_members m where (m.version_id,m.section,m.ref)=(d.version_id,d.section,d.ref)) limit 1
            """,version);
        invalid(db, """
            select 1 from kb_step_checks c left join kb_evidence_entities e
              on (e.version_id,e.finding_id,e.local_id,e.section)=(c.version_id,c.finding_id,c.step_id,'STEPS')
            where c.version_id=? and (e.local_id is null or
               (c.role='impactStepIds' and e.kind not in ('classification','assessment'))) limit 1
            """,version);
        invalid(db, """
            select 1 from kb_finding_index i left join kb_evidence_entities e
              on (e.version_id,e.finding_id,e.local_id,e.section)=(i.version_id,i.finding_id,i.primary_occurrence_id,'OCCURRENCES')
            where i.version_id=? and e.seq is null limit 1
            """,version);
        invalid(db, """
            select 1 from (
                select version_id,finding_id,step_id,lag(step_id) over(partition by finding_id order by ordinal) prev
                from kb_step_checks where version_id=? and role='primaryPath'
            ) p where prev is not null and not exists (
                select 1 from kb_evidence_entities e where e.version_id=p.version_id and e.finding_id=p.finding_id
                and e.section='EDGES' and e.from_step=p.prev and e.to_step=p.step_id
            ) limit 1
            """,version);
        db.execute("delete from kb_step_checks where version_id=?",version);
    }

    private static void invalid(DSLContext db, String sql, UUID version) {
        if (!db.fetch(sql,version).isEmpty()) throw new IllegalArgumentException("KB_REFERENCE_INVALID");
    }
}
