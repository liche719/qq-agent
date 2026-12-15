-- 2026-12-15 记忆周报（周报 + 整理建议）落库表。
--
-- 为什么单独一张表：memory_change_log 是逐条审计；周报是"一周一次的人话汇总 + 待确认建议"，
-- 面板/管理接口要能看最近几期，也能按需执行"应用建议"。独立表不污染记忆本体。
-- 需要在应用启动前（ddl-auto=validate）先执行本文件。
CREATE TABLE IF NOT EXISTS memory_weekly_report (
    id            BIGSERIAL PRIMARY KEY,
    user_id       VARCHAR(128) NOT NULL,
    -- DRY_RUN（只生成未发）/ DELIVERED（已发）
    kind          VARCHAR(16)  NOT NULL DEFAULT 'DRY_RUN',
    -- 短消息正文（≤4000）
    summary       VARCHAR(4000),
    -- 完整报告 JSON（体检数字 + 建议列表）
    report_json   TEXT,
    delivered     BOOLEAN      NOT NULL DEFAULT FALSE,
    delivered_at  TIMESTAMP,
    applied_at    TIMESTAMP,
    created_at    TIMESTAMP    NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_weekly_report_user_time
    ON memory_weekly_report (user_id, created_at DESC);
