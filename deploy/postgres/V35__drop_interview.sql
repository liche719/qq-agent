-- 2026-12-15 陪练（面试陪练）功能整块删除：清理由此遗留的表与列。
--
-- ⚠️ 执行顺序：先部署去掉陪练代码的新镜像，再执行本脚本。
-- 旧镜像还在跑时删列会让它的 SELECT / UPDATE 失败（它会读 coach_* 列、写 interview_round）。
DROP TABLE IF EXISTS interview_round;
ALTER TABLE user_profile DROP COLUMN IF EXISTS coach_mode;
ALTER TABLE user_profile DROP COLUMN IF EXISTS coach_session_id;
ALTER TABLE user_profile DROP COLUMN IF EXISTS coach_role;
