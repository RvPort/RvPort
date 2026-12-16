--liquibase formatted sql

--changeset rvport:0146-report-enhancement-suggestions
-- AI 增强扫描建议表：AI 复核会话产出的逐条目增强建议（KEEP/REMOVE/ADJUST），
-- 人工复核工作台接受/推翻后才生效；report_review_items 的伴生建议层，不改 findings 权威数据。
CREATE TABLE report_enhancement_suggestions (
    id uuid PRIMARY KEY,
    report_id uuid NOT NULL REFERENCES reports(id),
    item_id uuid NOT NULL REFERENCES report_review_items(id),
    verdict text NOT NULL CHECK (verdict IN ('KEEP','REMOVE','ADJUST')),
    confidence numeric NOT NULL CHECK (confidence >= 0 AND confidence <= 1),
    reason text NOT NULL,
    reason_en text NOT NULL,
    source_refs jsonb NOT NULL DEFAULT '[]'::jsonb,
    adjustment jsonb,
    state text NOT NULL DEFAULT 'PROPOSED' CHECK (state IN ('PROPOSED','ACCEPTED','OVERTURNED')),
    decided_by uuid REFERENCES users(id),
    decided_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT report_enhancement_suggestions_report_item_key UNIQUE (report_id, item_id),
    CONSTRAINT report_enhancement_suggestions_decision_complete_check CHECK (
        (state = 'PROPOSED' AND decided_by IS NULL AND decided_at IS NULL)
        OR (state IN ('ACCEPTED','OVERTURNED') AND decided_by IS NOT NULL AND decided_at IS NOT NULL)
    )
);
CREATE INDEX idx_enhancement_suggestions_report_state
    ON report_enhancement_suggestions(report_id, state);
-- 接受 ADJUST 建议的展示层落点（只合并展示字段，original_snapshot 不动）
ALTER TABLE report_review_items ADD COLUMN ai_enhancement jsonb;
