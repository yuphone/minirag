-- V1 基线：只建 schema，不建业务表。
-- 业务表由各自能力变更引入（auth / ingestion / retrieval / citation-integrity），
-- 避免 bootstrap 阶段偷偷长出业务模型。
CREATE SCHEMA IF NOT EXISTS ragkb;

COMMENT ON SCHEMA ragkb IS 'RAG 知识库应用 schema；业务表由后续迁移创建';
