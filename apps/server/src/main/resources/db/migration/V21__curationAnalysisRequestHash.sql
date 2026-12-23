-- #36 授权后模型分析幂等：同一幂等键只能对应同一请求体（assetIds / providerId / modelId）。
-- 仅新增列，不改写 V1–V20 既有表结构；升级前已存在的任务该列为空，服务端按既有字段逐项比对，
-- 新任务一律写入规范化请求体的 SHA-256 摘要，同一幂等键换了请求体返回 409 IDEMPOTENCY_CONFLICT。
ALTER TABLE curation_analysis_request ADD COLUMN request_hash VARCHAR(64) NULL;
