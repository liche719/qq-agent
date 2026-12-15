-- 2026-12-15 笨鱼的运行时设置（面板/管理接口改完立即生效，不用改 .env + 重启）。
--
-- 语义和 llm_scenario_setting 一样：**一行 = 一个设置被覆盖过**；没有行 = 用
-- application.yml / 环境变量里的默认值。传 null 删除该行（恢复默认），传空字符串则是
-- "明确设成空"（用于清空补充提示词）。
--
-- 当前 key：directPrompt / groupPrompt / groupRequireMention / groupAsOwner /
--           groupHistoryLimit / messageHandlingMode
--
-- ⚠️ 生产 ddl-auto: validate：先在生产库执行本脚本，再部署镜像。
CREATE TABLE IF NOT EXISTS agent_setting (
    setting_key   VARCHAR(64) PRIMARY KEY,
    setting_value TEXT,
    updated_at    TIMESTAMP(6) NOT NULL
);
