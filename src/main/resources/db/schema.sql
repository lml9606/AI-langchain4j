-- ============================================================
-- AI Agent 业务表结构（PostgreSQL + pgvector）
-- 幂等脚本：应用启动后由 SchemaInitializer 异步执行
-- 注意：LangGraph4j Checkpoint 相关表由 PostgresSaver.setup() 自动创建，不在此维护
-- ============================================================

-- 向量扩展（pgvector/pgvector:pg16 镜像已内置）
CREATE EXTENSION IF NOT EXISTS vector;

-- 用户表（JWT 认证：BCrypt 密码哈希，用户名全局唯一；user_id 直接作为数据隔离维度）
CREATE TABLE IF NOT EXISTS ai_user (
    id            BIGSERIAL PRIMARY KEY,
    username      VARCHAR(64)  NOT NULL UNIQUE,           -- 登录名（注册时唯一校验，查询走唯一索引）
    password_hash VARCHAR(128) NOT NULL,                  -- BCrypt 哈希（含盐，不可逆；明文永不落库）
    role          VARCHAR(16)  NOT NULL DEFAULT 'USER',   -- 角色：USER / SUPPORT / ADMIN（注册默认 USER；客服和管理员由运维 SQL 指定）
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now()
);
-- 存量库迁移：旧表补 role 列（幂等；新库 CREATE 已含该列，此处自动跳过）
ALTER TABLE ai_user ADD COLUMN IF NOT EXISTS role VARCHAR(16) NOT NULL DEFAULT 'USER';

-- ============================================================
-- 空间与权限：每个用户一个 PERSONAL 空间，第一阶段最多加入一个 BUSINESS 空间
-- ============================================================
CREATE TABLE IF NOT EXISTS ai_tenant (
    id            BIGSERIAL PRIMARY KEY,
    tenant_code   VARCHAR(64) NOT NULL UNIQUE,
    name          VARCHAR(128) NOT NULL,
    space_type    VARCHAR(16) NOT NULL,
    owner_user_id VARCHAR(64),
    status        VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_tenant_space_type CHECK (space_type IN ('PERSONAL', 'BUSINESS')),
    CONSTRAINT ck_tenant_status CHECK (status IN ('ACTIVE', 'DISABLED'))
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_tenant_personal_owner
    ON ai_tenant (owner_user_id) WHERE space_type = 'PERSONAL';

CREATE TABLE IF NOT EXISTS ai_department (
    id          BIGSERIAL PRIMARY KEY,
    tenant_id   BIGINT NOT NULL REFERENCES ai_tenant(id),
    parent_id   BIGINT REFERENCES ai_department(id),
    dept_code   VARCHAR(64) NOT NULL,
    name        VARCHAR(128) NOT NULL,
    status      VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uk_department_code UNIQUE (tenant_id, dept_code),
    CONSTRAINT ck_department_status CHECK (status IN ('ACTIVE', 'DISABLED'))
);
CREATE INDEX IF NOT EXISTS idx_department_tenant ON ai_department (tenant_id, parent_id);

CREATE TABLE IF NOT EXISTS ai_tenant_member (
    id                  BIGSERIAL PRIMARY KEY,
    tenant_id           BIGINT NOT NULL REFERENCES ai_tenant(id),
    user_id             VARCHAR(64) NOT NULL,
    department_id       BIGINT REFERENCES ai_department(id),
    role_code           VARCHAR(16) NOT NULL DEFAULT 'USER',
    status              VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    single_business_key VARCHAR(64),
    joined_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uk_tenant_member UNIQUE (tenant_id, user_id),
    CONSTRAINT ck_tenant_member_role CHECK (role_code IN ('USER', 'SUPPORT', 'ADMIN')),
    CONSTRAINT ck_tenant_member_status CHECK (status IN ('ACTIVE', 'DISABLED'))
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_tenant_member_single_business
    ON ai_tenant_member (single_business_key) WHERE single_business_key IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_tenant_member_user ON ai_tenant_member (user_id, status);

-- 会话表
CREATE TABLE IF NOT EXISTS ai_conversation (
    id              BIGSERIAL PRIMARY KEY,
    conversation_id VARCHAR(64)  NOT NULL UNIQUE,          -- 业务会话 ID（同时作为 LangGraph thread_id）
    user_id         VARCHAR(64)  NOT NULL,
    title           VARCHAR(256),                          -- 会话标题（取首条用户消息截断）
    status          VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',-- ACTIVE / CLOSED
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_conversation_user ON ai_conversation (user_id, created_at DESC);

-- 消息表（全量对话事实源：user/assistant 只追加；segment_id 标记话题段归属）
CREATE TABLE IF NOT EXISTS ai_message (
    id              BIGSERIAL PRIMARY KEY,
    conversation_id VARCHAR(64) NOT NULL,
    role            VARCHAR(16) NOT NULL,                  -- user / assistant / system
    content         TEXT        NOT NULL,
    model           VARCHAR(64),
    token_usage     INTEGER,                               -- 该条消息消耗 token 数
    segment_id      INTEGER,                               -- 话题段归属（user 落库后回填；assistant 继承同轮 user）
    dedupe_key      VARCHAR(160),                          -- 系统消息幂等键（补偿等系统消息）；普通对话为空
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_message_conversation ON ai_message (conversation_id, id);
-- 段内查询索引：生成视图/摘要按段号过滤（切回旧话题时不混入他段消息）
CREATE INDEX IF NOT EXISTS idx_message_segment ON ai_message (conversation_id, segment_id, id);
-- 已存在表补列（幂等）
ALTER TABLE ai_message ADD COLUMN IF NOT EXISTS segment_id INTEGER;
-- 已存在表补列（幂等）：assistant 消息的检索上下文快照（截断存储），
-- 改写视图锚定资料原文用（追问指代消解不锚定可能带偏的生成答案）；user 消息为空
ALTER TABLE ai_message ADD COLUMN IF NOT EXISTS context TEXT;
ALTER TABLE ai_message ADD COLUMN IF NOT EXISTS dedupe_key VARCHAR(160);
-- 系统消息幂等键：多个实例并发补偿同一消息时，最多落一条助手回复；NULL 不参与唯一约束
CREATE UNIQUE INDEX IF NOT EXISTS uk_message_dedupe ON ai_message (dedupe_key);

-- 会话段摘要表（话题段索引：不存对话内容，只记段的 topic/摘要/起点/摘要进度，
-- 消息内容全在 ai_message，靠消息的 segment_id 与段号关联）
CREATE TABLE IF NOT EXISTS ai_conversation_summary (
    id                 BIGSERIAL PRIMARY KEY,
    conversation_id    VARCHAR(64) NOT NULL,
    segment_id         INTEGER NOT NULL,              -- 会话内话题段序号（从1递增）
    topic              VARCHAR(128),                  -- 话题标签（改写器输出）
    content            TEXT NOT NULL,                 -- 段摘要内容（增量追加）
    start_message_id   BIGINT,                        -- 段起点消息id（含）
    covered_message_id BIGINT,                        -- 摘要已覆盖到的消息id（增量锚点，可空）
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (conversation_id, segment_id)
);
CREATE INDEX IF NOT EXISTS idx_summary_conversation ON ai_conversation_summary (conversation_id, segment_id);

-- 历史数据回填（幂等）：把旧消息按段区间打上段号（只补空值，新数据不触碰）
UPDATE ai_message m
SET segment_id = sub.segment_id
FROM (
    SELECT s.conversation_id, s.segment_id, s.start_message_id,
           COALESCE(LEAD(s.start_message_id) OVER (PARTITION BY s.conversation_id ORDER BY s.segment_id),
                    9223372036854775807) AS next_start
    FROM ai_conversation_summary s
) sub
WHERE m.conversation_id = sub.conversation_id
  AND m.id >= sub.start_message_id
  AND m.id < sub.next_start
  AND m.segment_id IS NULL;

-- 知识块表（pgvector 向量检索）
CREATE TABLE IF NOT EXISTS ai_knowledge_chunk (
    id           BIGSERIAL PRIMARY KEY,
    content      TEXT NOT NULL,
    embedding    vector(1024),                             -- text-embedding-v3 输出维度
    metadata     JSONB,                                    -- 来源、标签等扩展信息
    document_id  VARCHAR(64),                              -- 逻辑文档 ID（同一次导入的父/子块共享）
    version      INTEGER NOT NULL DEFAULT 1,               -- 文档版本（同 document_id 重新导入时递增）
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);
-- 已存在表补列（幂等）：所属用户（NULL = 公共库对所有用户可见；非 NULL 仅本用户可见/可查）
ALTER TABLE ai_knowledge_chunk ADD COLUMN IF NOT EXISTS user_id VARCHAR(64);
-- 用户隔离检索索引：混合检索双通道均按 (user_id, id) 过滤，支撑单用户知识库下推
CREATE INDEX IF NOT EXISTS idx_knowledge_user ON ai_knowledge_chunk (user_id);
-- 已存在表补列（幂等）：知识块更新时间（知识治理更新闭环审计）
ALTER TABLE ai_knowledge_chunk ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ;
-- 已存在表补列（幂等）：父子分块结构（文档导入：父块存整章上下文不嵌入，子块嵌入供检索）
ALTER TABLE ai_knowledge_chunk ADD COLUMN IF NOT EXISTS parent_id BIGINT;
ALTER TABLE ai_knowledge_chunk ADD COLUMN IF NOT EXISTS chunk_type VARCHAR(8) NOT NULL DEFAULT 'CHILD';
ALTER TABLE ai_knowledge_chunk ADD COLUMN IF NOT EXISTS title VARCHAR(256);
-- 文档版本：document_id 标识逻辑文档，version 标识该文档的一次完整导入；父/子块共享同一组值
ALTER TABLE ai_knowledge_chunk ADD COLUMN IF NOT EXISTS document_id VARCHAR(64);
ALTER TABLE ai_knowledge_chunk ADD COLUMN IF NOT EXISTS version INTEGER NOT NULL DEFAULT 1;
-- 父子关联索引：命中子块后按 parent_id 取兄弟块/父块（滑窗装配与父块内容重建）
CREATE INDEX IF NOT EXISTS idx_knowledge_parent ON ai_knowledge_chunk (parent_id);
-- 文档版本索引：按用户 + 文档版本过滤 / 清理旧版本
CREATE INDEX IF NOT EXISTS idx_knowledge_document
    ON ai_knowledge_chunk (user_id, document_id, version);
-- HNSW 向量索引（余弦距离；写入量大的场景可考虑先写后建索引）
CREATE INDEX IF NOT EXISTS idx_knowledge_embedding
    ON ai_knowledge_chunk USING hnsw (embedding vector_cosine_ops);

-- 混合检索稀疏通道：稀疏向量列（jieba 分词 + log-TF 加权 + hashing trick → pgvector sparsevec，2^20 维槽位）；
-- 与稠密语义向量双路召回 RRF 融合：稠密管"语义泛化"，稀疏管"专有名词/型号/缩写精确命中"
ALTER TABLE ai_knowledge_chunk ADD COLUMN IF NOT EXISTS sparse_vector sparsevec(1048576);
-- 稀疏向量 HNSW 索引（内积；稀疏向量均已 L2 归一化，内积即余弦相似度）
CREATE INDEX IF NOT EXISTS idx_knowledge_sparse
    ON ai_knowledge_chunk USING hnsw (sparse_vector sparsevec_ip_ops);
-- 历史词面通道（pg_trgm GIN 索引）已由稀疏向量通道取代：删除旧索引避免双份维护开销（扩展本身保留）
DROP INDEX IF EXISTS idx_knowledge_content_trgm;

-- 文档主表（文档聚合根）：active_version 是"当前对外可读版本"的唯一事实来源。
-- 导入时先写新版本块但不改指针，成功后只更新这一行；因此切换成本与文档大小无关，
-- 导入中的新版本对检索完全不可见，失败也不会污染旧版本。
CREATE TABLE IF NOT EXISTS ai_document (
    id             BIGSERIAL PRIMARY KEY,
    document_id    VARCHAR(64) NOT NULL,                  -- 逻辑文档 ID（与 ai_knowledge_chunk.document_id 对应）
    user_id        VARCHAR(64) NOT NULL,                  -- 归属用户（私有库）
    active_version INTEGER     NOT NULL DEFAULT 0,        -- 当前对外可读版本；0 = 尚未成功导入过
    status         VARCHAR(16) NOT NULL DEFAULT 'READY',  -- READY / IMPORTING / FAILED（导入互斥与可观测）
    content_hash   VARCHAR(64),                           -- 内容指纹（SHA-256），用于识别无变更重传
    source         VARCHAR(512),                          -- 来源（文件名等，便于运维定位）
    activated_at   TIMESTAMPTZ,                           -- 最近一次成功发布时间（旧版本保留窗口起点）
    purged_at      TIMESTAMPTZ,                           -- 最近一次旧版本回收时间（避免重复全量扫描）
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uk_document_user UNIQUE (document_id, user_id)
);
-- 文档列表/管理页索引：按用户 + 最近更新时间倒序
CREATE INDEX IF NOT EXISTS idx_document_user ON ai_document (user_id, updated_at DESC);
-- 旧版本回收扫描索引：按发布时间取已过保留期的文档
CREATE INDEX IF NOT EXISTS idx_document_purge ON ai_document (activated_at);

-- 存量回填（幂等）：已有文档按块里的 MAX(version) 作为当前可读版本；
-- document_id 为空的存量块不参与（检索侧对其保留"不按版本过滤"的旧行为）。
INSERT INTO ai_document (document_id, user_id, active_version, status, activated_at)
SELECT c.document_id, c.user_id, MAX(c.version), 'READY', now()
FROM ai_knowledge_chunk c
WHERE c.document_id IS NOT NULL
  AND c.user_id IS NOT NULL
GROUP BY c.document_id, c.user_id
ON CONFLICT (document_id, user_id) DO NOTHING;

-- 工具演示数据表：读工具查询、写工具修改的对象（按 user_id 隔离，不同用户互不可见）
CREATE TABLE IF NOT EXISTS ai_tool_demo_record (
    id         BIGSERIAL PRIMARY KEY,
    user_id    VARCHAR(64)  NOT NULL,
    title      VARCHAR(200) NOT NULL,
    content    TEXT,
    status     VARCHAR(16)  NOT NULL DEFAULT 'OPEN',   -- OPEN / DONE
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_tool_demo_user ON ai_tool_demo_record (user_id, status, id);

-- 工具确认/执行台账：从待确认到执行结束的唯一业务事实源。
-- Redis 只保存当前待确认动作作为短期授权；本表记录确认状态与执行结果。
CREATE TABLE IF NOT EXISTS ai_tool_execution (
    id              BIGSERIAL PRIMARY KEY,
    execution_id    VARCHAR(128) NOT NULL,                -- 幂等键（当前= confirmationId）
    user_id         VARCHAR(64)  NOT NULL,
    conversation_id VARCHAR(64)  NOT NULL,
    tool            VARCHAR(64)  NOT NULL,
    args_hash       VARCHAR(64),                          -- 参数指纹：同键不同参直接拒绝
    args_json       TEXT,                                 -- 实际执行参数（PENDING 阶段为待确认参数）
    summary         TEXT,                                 -- 确认卡片摘要
    risk            VARCHAR(16),                          -- READ_ONLY / WRITE 等风险等级
    expires_at      TIMESTAMPTZ,                          -- 待确认动作过期时间（展示/审计用）
    status          VARCHAR(16)  NOT NULL,                -- PENDING / RUNNING / SUCCEEDED / FAILED / CANCELLED
    attempt_count   INT          NOT NULL DEFAULT 0,      -- 已接管执行次数（含僵尸执行重试）
    started_at      TIMESTAMPTZ,                          -- 最近一次进入 RUNNING 的时间
    finished_at     TIMESTAMPTZ,                          -- 最近一次进入终态的时间
    result          TEXT,                                 -- 成功结果（重放时原样返回）
    error_code      VARCHAR(64),
    error_message   TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uk_tool_execution UNIQUE (user_id, execution_id)
);
ALTER TABLE ai_tool_execution ADD COLUMN IF NOT EXISTS summary TEXT;
ALTER TABLE ai_tool_execution ADD COLUMN IF NOT EXISTS risk VARCHAR(16);
ALTER TABLE ai_tool_execution ADD COLUMN IF NOT EXISTS expires_at TIMESTAMPTZ;
ALTER TABLE ai_tool_execution ADD COLUMN IF NOT EXISTS args_json TEXT;
ALTER TABLE ai_tool_execution ADD COLUMN IF NOT EXISTS attempt_count INT NOT NULL DEFAULT 0;
ALTER TABLE ai_tool_execution ADD COLUMN IF NOT EXISTS started_at TIMESTAMPTZ;
ALTER TABLE ai_tool_execution ADD COLUMN IF NOT EXISTS finished_at TIMESTAMPTZ;
CREATE INDEX IF NOT EXISTS idx_tool_execution_user ON ai_tool_execution (user_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_tool_execution_status ON ai_tool_execution (status, updated_at);
CREATE INDEX IF NOT EXISTS idx_tool_execution_pending ON ai_tool_execution (status, expires_at);

-- 工单表（运营闭环：转人工自动建单，运营回复后结单；根因字段驱动知识治理）
CREATE TABLE IF NOT EXISTS ai_ticket (
    id              BIGSERIAL PRIMARY KEY,
    ticket_no       VARCHAR(64)  NOT NULL UNIQUE,        -- 工单号（展示用）
    user_id         VARCHAR(64)  NOT NULL,
    conversation_id VARCHAR(64)  NOT NULL,               -- 触发转人工的会话
    question        TEXT         NOT NULL,               -- 触发转人工的问题
    root_cause      VARCHAR(32),                         -- 检索根因（KNOWLEDGE_MISSING 等，可空）
    status          VARCHAR(16)  NOT NULL DEFAULT 'OPEN',-- OPEN / RESOLVED / CLOSED
    assignee        VARCHAR(64),                         -- 处理人（运营侧）
    reply           TEXT,                                -- 运营回复（知识补录后告知用户）
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    resolved_at     TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS idx_ticket_user ON ai_ticket (user_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_ticket_status ON ai_ticket (status, created_at DESC);

-- 敏感词表（输出侧审核：生成答案命中任一启用词即拦截替换为拒答文案；专业场景应接入内容安全 API）
CREATE TABLE IF NOT EXISTS ai_sensitive_word (
    id         BIGSERIAL PRIMARY KEY,
    word       VARCHAR(128) NOT NULL UNIQUE,             -- 敏感词（字面包含匹配）
    enabled    BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- Prompt 配置表（配置化版本化：DB 覆盖代码默认值，保存后热生效；version 每次保存递增）
-- 企业级可扩展 ai_prompt_version 历史表做多版本回滚，此处保留当前生效版本 + 版本号
CREATE TABLE IF NOT EXISTS ai_prompt_config (
    id         BIGSERIAL PRIMARY KEY,
    prompt_key VARCHAR(64) NOT NULL UNIQUE,              -- 提示词 key（对应 PromptTemplates 常量名）
    prompt_text TEXT NOT NULL,                           -- 生效文本（覆盖代码默认值）
    version    INTEGER     NOT NULL DEFAULT 1,           -- 版本号（每次保存 +1，支持审计）
    updated_by VARCHAR(64),                              -- 最后修改人
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- 报名表：用户报名业务的事实记录；所有查询按 user_id 隔离
CREATE TABLE IF NOT EXISTS enrollment (
    id             BIGSERIAL PRIMARY KEY,
    enrollment_no  VARCHAR(64)   NOT NULL UNIQUE,        -- 报名单号（展示与幂等定位）
    user_id        VARCHAR(64)   NOT NULL,
    applicant_name VARCHAR(64)   NOT NULL,                -- 报名人姓名
    phone          VARCHAR(32),
    amount         NUMERIC(18,2) NOT NULL DEFAULT 0,      -- 报名金额
    remark         VARCHAR(500),
    created_at     TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ   NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_enrollment_user ON enrollment (user_id, created_at DESC);

-- 额度表：按用户 + 活动 + 月份维度记录额度
CREATE TABLE IF NOT EXISTS quota (
    id           BIGSERIAL PRIMARY KEY,
    activity_no  VARCHAR(64)   NOT NULL,                  -- 活动编号
    enrollment_no VARCHAR(64),                             -- 关联报名单号（可空）
    user_id      VARCHAR(64)   NOT NULL,
    month        VARCHAR(7)    NOT NULL,                  -- 月份 YYYY-MM
    quota_type   VARCHAR(32)   NOT NULL DEFAULT 'DEFAULT', -- 额度类型，例如 DEFAULT / TRAINING
    total_amount NUMERIC(18,2) NOT NULL DEFAULT 0,        -- 总额度
    used_amount  NUMERIC(18,2) NOT NULL DEFAULT 0,        -- 已用额度
    created_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT ck_quota_amount CHECK (total_amount >= 0 AND used_amount >= 0 AND used_amount <= total_amount)
);
ALTER TABLE quota ADD COLUMN IF NOT EXISTS enrollment_no VARCHAR(64);
CREATE UNIQUE INDEX IF NOT EXISTS uk_quota_user_activity_month
    ON quota (user_id, activity_no, month);
CREATE INDEX IF NOT EXISTS idx_quota_user ON quota (user_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_quota_user_enrollment
    ON quota (user_id, enrollment_no, created_at DESC);

-- 交易表：额度变动流水；quota_id 为所属额度记录，enrollment_id 可关联报名单
CREATE TABLE IF NOT EXISTS quota_transaction (
    id               BIGSERIAL PRIMARY KEY,
    transaction_no   VARCHAR(64)   NOT NULL UNIQUE,       -- 交易流水号
    user_id          VARCHAR(64)   NOT NULL,
    quota_id         BIGINT        NOT NULL,               -- 所属额度记录
    enrollment_id    BIGINT,                               -- 可选关联报名单
    transaction_type VARCHAR(32)   NOT NULL,               -- DEDUCT / REFUND / ADJUST / RECHARGE
    amount           NUMERIC(18,2) NOT NULL,               -- 交易金额（正数，方向由类型表达）
    remark           VARCHAR(500),
    created_at       TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ   NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_transaction_user ON quota_transaction (user_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_transaction_quota ON quota_transaction (quota_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_transaction_enrollment ON quota_transaction (enrollment_id, created_at DESC);

-- ============================================================
-- 用户长期记忆（跨会话稳定偏好/事实；不是对话历史）
-- 同一用户 + 类型 + key 唯一：同一含义反复出现时覆盖更新，不无限堆积
-- ============================================================
CREATE TABLE IF NOT EXISTS ai_user_memory (
    id                     BIGSERIAL PRIMARY KEY,
    user_id                VARCHAR(64) NOT NULL,
    memory_type            VARCHAR(32) NOT NULL,           -- PREFERENCE / FACT / TASK_CONSTRAINT / TEMPORARY
    memory_key             VARCHAR(64) NOT NULL,           -- 稳定短标签（如 answer_style）
    content                TEXT        NOT NULL,           -- 一句话事实（可展示、可编辑）
    importance             DOUBLE PRECISION NOT NULL DEFAULT 0.5, -- 0~1，召回排序用
    confidence             DOUBLE PRECISION,               -- 模型对本条记忆的置信度（0~1）
    status                 VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',  -- CANDIDATE（待晋升）/ ACTIVE（可召回）
    seen_count             INT         NOT NULL DEFAULT 1, -- 同一 key 被抽取到的次数，用于候选晋升
    valid_from             TIMESTAMPTZ NOT NULL DEFAULT now(), -- 当前内容开始生效的时间
    source_conversation_id VARCHAR(64),                    -- 来源会话（审计/追溯用）
    source_message_id      VARCHAR(128),                   -- 来源消息 ID，用于抽取幂等
    source_quote           TEXT,                           -- 用户原话片段，便于纠错和审计
    extractor_version      VARCHAR(32),                    -- 抽取规则/提示词版本，便于灰度和回滚
    expires_at             TIMESTAMPTZ,                    -- 过期时间；NULL 表示永久
    last_used_at           TIMESTAMPTZ,                    -- 最近一次被召回注入的时间
    hit_count              INT         NOT NULL DEFAULT 0, -- 被召回注入次数
    created_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uk_user_memory UNIQUE (user_id, memory_type, memory_key),
    CONSTRAINT ck_user_memory_importance CHECK (importance >= 0 AND importance <= 1)
);
CREATE INDEX IF NOT EXISTS idx_user_memory_recall
    ON ai_user_memory (user_id, importance DESC, updated_at DESC);
-- 老库补列：CREATE TABLE IF NOT EXISTS 不会改已有表，这里显式补齐新字段
ALTER TABLE ai_user_memory ADD COLUMN IF NOT EXISTS confidence DOUBLE PRECISION;
ALTER TABLE ai_user_memory ADD COLUMN IF NOT EXISTS status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE';
ALTER TABLE ai_user_memory ADD COLUMN IF NOT EXISTS seen_count INT NOT NULL DEFAULT 1;
ALTER TABLE ai_user_memory ADD COLUMN IF NOT EXISTS valid_from TIMESTAMPTZ NOT NULL DEFAULT now();
ALTER TABLE ai_user_memory ADD COLUMN IF NOT EXISTS source_message_id VARCHAR(128);
ALTER TABLE ai_user_memory ADD COLUMN IF NOT EXISTS source_quote TEXT;
ALTER TABLE ai_user_memory ADD COLUMN IF NOT EXISTS extractor_version VARCHAR(32);
CREATE INDEX IF NOT EXISTS idx_user_memory_active_recall
    ON ai_user_memory (user_id, status, importance DESC, updated_at DESC);

-- ============================================================
-- 记忆变更历史：主表保持一 key 一行，旧内容写到这里，避免历史行破坏唯一约束
-- ============================================================
CREATE TABLE IF NOT EXISTS ai_user_memory_history (
    id          BIGSERIAL PRIMARY KEY,
    memory_id   BIGINT      NOT NULL,
    user_id     VARCHAR(64) NOT NULL,
    memory_type VARCHAR(32) NOT NULL,
    memory_key  VARCHAR(64) NOT NULL,
    old_content TEXT        NOT NULL,
    new_content TEXT        NOT NULL,
    change_source VARCHAR(16) NOT NULL, -- EXTRACT / MANUAL
    changed_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_user_memory_history_memory
    ON ai_user_memory_history (memory_id, changed_at DESC);
CREATE INDEX IF NOT EXISTS idx_user_memory_history_user
    ON ai_user_memory_history (user_id, changed_at DESC);

-- ============================================================
-- 记忆抽取任务：同一 message_id 只抽取一次，避免重投/重试重复沉淀
-- ============================================================
CREATE TABLE IF NOT EXISTS ai_memory_extract_task (
    message_id     VARCHAR(128) PRIMARY KEY,
    user_id        VARCHAR(64) NOT NULL,
    conversation_id VARCHAR(64) NOT NULL,
    status         VARCHAR(16) NOT NULL DEFAULT 'RUNNING', -- RUNNING / DONE / FAILED
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- ============================================================
-- 多步写运行台账（一次确认 = 一个 run）
-- run_id 即 confirmationId：确认令牌只保存短期授权，执行事实以本表 + ai_tool_execution 为准
-- ============================================================
CREATE TABLE IF NOT EXISTS ai_task_run (
    run_id          VARCHAR(64) PRIMARY KEY,
    user_id         VARCHAR(64) NOT NULL,
    conversation_id VARCHAR(64) NOT NULL,
    status          VARCHAR(16) NOT NULL,              -- PENDING / RUNNING / SUCCEEDED
                                                       -- PARTIAL_FAILED（部分步成功）/ FAILED / CANCELLED
    current_step    INT         NOT NULL DEFAULT 0,    -- 已完成到最后一步的序号；失败时为失败步
    total_steps     INT         NOT NULL DEFAULT 1,
    plan_json       TEXT        NOT NULL,              -- 计划快照（工具 + 参数），用于重放与审计
    result          TEXT,                              -- 成功汇总（重放时原样返回）
    error_code      VARCHAR(64),
    error_message   TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- 兼容早期 ai_task_run：旧表使用 id/workflow_id/reply_saved，新确认链路使用 run_id。
-- 不使用 DO $$：Spring SQL 脚本切分器会按分号拆分匿名块。这里用无条件幂等 DDL
-- 兼容新旧两种表结构，并保留旧列只用于升级期兼容。
ALTER TABLE ai_task_run ADD COLUMN IF NOT EXISTS id VARCHAR(64);
ALTER TABLE ai_task_run ADD COLUMN IF NOT EXISTS run_id VARCHAR(64);
ALTER TABLE ai_task_run ADD COLUMN IF NOT EXISTS total_steps INT;
ALTER TABLE ai_task_run ADD COLUMN IF NOT EXISTS workflow_id VARCHAR(64);
ALTER TABLE ai_task_run ADD COLUMN IF NOT EXISTS reply_saved BOOLEAN;
ALTER TABLE ai_task_run ALTER COLUMN id SET DEFAULT md5(random()::text || clock_timestamp()::text);
ALTER TABLE ai_task_run ALTER COLUMN workflow_id DROP NOT NULL;
ALTER TABLE ai_task_run ALTER COLUMN reply_saved DROP NOT NULL;
UPDATE ai_task_run
SET run_id = COALESCE(
        NULLIF(to_jsonb(ai_task_run)->>'id', ''),
        NULLIF(to_jsonb(ai_task_run)->>'confirmation_id', ''),
        md5(random()::text || clock_timestamp()::text))
WHERE run_id IS NULL;
UPDATE ai_task_run
SET total_steps = GREATEST(COALESCE(current_step, 0), 1)
WHERE total_steps IS NULL;
ALTER TABLE ai_task_run ALTER COLUMN run_id SET NOT NULL;
ALTER TABLE ai_task_run ALTER COLUMN total_steps SET DEFAULT 1;
ALTER TABLE ai_task_run ALTER COLUMN total_steps SET NOT NULL;
CREATE UNIQUE INDEX IF NOT EXISTS uk_task_run_run_id ON ai_task_run (run_id);
CREATE INDEX IF NOT EXISTS idx_task_run_conversation
    ON ai_task_run (conversation_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_task_run_status ON ai_task_run (status, updated_at);

-- 执行台账补多步归属：run_id 指向 ai_task_run，step_no 从 1 开始
ALTER TABLE ai_tool_execution ADD COLUMN IF NOT EXISTS run_id VARCHAR(64);
ALTER TABLE ai_tool_execution ADD COLUMN IF NOT EXISTS step_no INT;
CREATE INDEX IF NOT EXISTS idx_tool_execution_run ON ai_tool_execution (run_id, step_no);

-- ============================================================
-- Skill 平台（首个生产 Skill：客服商户额度未使用诊断）
-- ============================================================
CREATE EXTENSION IF NOT EXISTS pgcrypto;

-- Skill 聚合根：运行状态只保存在这里，版本自身不再维护 DISABLED，避免双权威。
CREATE TABLE IF NOT EXISTS ai_skill (
    id                 BIGSERIAL PRIMARY KEY,
    skill_code         VARCHAR(64)  NOT NULL UNIQUE,
    name               VARCHAR(128) NOT NULL,
    description        TEXT         NOT NULL DEFAULT '',
    runtime_status     VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    current_version_id BIGINT,
    current_version    INTEGER,
    created_by         VARCHAR(64)  NOT NULL,
    updated_by         VARCHAR(64)  NOT NULL,
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT ck_skill_runtime_status
        CHECK (runtime_status IN ('ACTIVE', 'DISABLED', 'DEPRECATED'))
);
ALTER TABLE ai_skill ADD COLUMN IF NOT EXISTS scope_type VARCHAR(16) NOT NULL DEFAULT 'SYSTEM';
ALTER TABLE ai_skill ADD COLUMN IF NOT EXISTS space_scope VARCHAR(16) NOT NULL DEFAULT 'BUSINESS';
ALTER TABLE ai_skill ADD COLUMN IF NOT EXISTS owner_tenant_id BIGINT;
ALTER TABLE ai_skill ADD COLUMN IF NOT EXISTS owner_user_id VARCHAR(64);
CREATE INDEX IF NOT EXISTS idx_skill_runtime_status ON ai_skill (runtime_status, updated_at DESC);
CREATE INDEX IF NOT EXISTS idx_skill_scope
    ON ai_skill (scope_type, owner_tenant_id, owner_user_id);
CREATE INDEX IF NOT EXISTS idx_skill_space_scope
    ON ai_skill (space_scope, runtime_status);

-- 不可变 Skill 版本。manifest_json 使用 TEXT 保存原始规范化文本，checksum 可逐字复算。
CREATE TABLE IF NOT EXISTS ai_skill_version (
    id                BIGSERIAL PRIMARY KEY,
    skill_id          BIGINT      NOT NULL REFERENCES ai_skill(id),
    version           INTEGER     NOT NULL,
    status            VARCHAR(24) NOT NULL,
    workflow_type     VARCHAR(64) NOT NULL,
    manifest_json     TEXT        NOT NULL,
    manifest_checksum VARCHAR(64) NOT NULL,
    published_by      VARCHAR(64),
    published_at      TIMESTAMPTZ,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uk_skill_version UNIQUE (skill_id, version),
    CONSTRAINT ck_skill_version_status
        CHECK (status IN ('DRAFT', 'VALIDATING', 'VALIDATION_FAILED', 'READY', 'PUBLISHED', 'DEPRECATED'))
);
CREATE INDEX IF NOT EXISTS idx_skill_version_published
    ON ai_skill_version (skill_id, status, version DESC);

-- 数据库兜底：PUBLISHED 版本的执行内容不可原地修改，只能新增版本。
CREATE OR REPLACE FUNCTION reject_published_skill_version_mutation()
RETURNS trigger AS '
BEGIN
    IF OLD.status = ''PUBLISHED'' AND (
        NEW.skill_id IS DISTINCT FROM OLD.skill_id
        OR NEW.version IS DISTINCT FROM OLD.version
        OR NEW.workflow_type IS DISTINCT FROM OLD.workflow_type
        OR NEW.manifest_json IS DISTINCT FROM OLD.manifest_json
        OR NEW.manifest_checksum IS DISTINCT FROM OLD.manifest_checksum
    ) THEN
        RAISE EXCEPTION ''published skill version is immutable'';
    END IF;
    RETURN NEW;
END;
' LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_skill_version_immutable ON ai_skill_version;
CREATE TRIGGER trg_skill_version_immutable
BEFORE UPDATE ON ai_skill_version
FOR EACH ROW EXECUTE FUNCTION reject_published_skill_version_mutation();

-- Skill 配置审计。
CREATE TABLE IF NOT EXISTS ai_skill_audit (
    id               BIGSERIAL PRIMARY KEY,
    skill_id         BIGINT      NOT NULL,
    version_id       BIGINT,
    action           VARCHAR(32) NOT NULL,
    before_checksum  VARCHAR(64),
    after_checksum   VARCHAR(64),
    operator         VARCHAR(64) NOT NULL,
    reason           VARCHAR(512) NOT NULL DEFAULT '',
    idempotency_key  VARCHAR(128),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_skill_audit_skill ON ai_skill_audit (skill_id, created_at DESC);
CREATE UNIQUE INDEX IF NOT EXISTS uk_skill_audit_idempotency
    ON ai_skill_audit (idempotency_key) WHERE idempotency_key IS NOT NULL;

-- 企业 Skill 授权：可以授权给部门、角色或个人。
CREATE TABLE IF NOT EXISTS ai_skill_grant (
    id             BIGSERIAL PRIMARY KEY,
    tenant_id      BIGINT NOT NULL REFERENCES ai_tenant(id),
    skill_id       BIGINT NOT NULL REFERENCES ai_skill(id),
    principal_type VARCHAR(16) NOT NULL,
    principal_id   VARCHAR(64) NOT NULL,
    status         VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    expires_at     TIMESTAMPTZ,
    granted_by     VARCHAR(64) NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uk_skill_grant UNIQUE (tenant_id, skill_id, principal_type, principal_id),
    CONSTRAINT ck_skill_grant_principal CHECK (principal_type IN ('USER', 'DEPARTMENT', 'ROLE')),
    CONSTRAINT ck_skill_grant_status CHECK (status IN ('ACTIVE', 'DISABLED'))
);
CREATE INDEX IF NOT EXISTS idx_skill_grant_lookup
    ON ai_skill_grant (tenant_id, principal_type, principal_id, status);

-- 用户在当前空间中的 Skill 安装状态；安装不复制 Skill 实现。
CREATE TABLE IF NOT EXISTS ai_skill_install (
    id                BIGSERIAL PRIMARY KEY,
    tenant_id         BIGINT NOT NULL REFERENCES ai_tenant(id),
    user_subject      VARCHAR(160) NOT NULL,
    skill_id          BIGINT NOT NULL REFERENCES ai_skill(id),
    installed_version INTEGER NOT NULL,
    status            VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    installed_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uk_skill_install UNIQUE (tenant_id, user_subject, skill_id),
    CONSTRAINT ck_skill_install_status CHECK (status IN ('ACTIVE', 'DISABLED'))
);
CREATE INDEX IF NOT EXISTS idx_skill_install_subject
    ON ai_skill_install (tenant_id, user_subject, status);

-- 商户主数据：商户编号稳定，owner_user_id 关联当前报名/额度数据归属。
CREATE TABLE IF NOT EXISTS ai_merchant (
    id            BIGSERIAL PRIMARY KEY,
    tenant_id     BIGINT,
    merchant_no   VARCHAR(64) NOT NULL,
    merchant_name VARCHAR(128) NOT NULL,
    owner_user_id VARCHAR(64) NOT NULL,
    status        VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_by    VARCHAR(64) NOT NULL,
    updated_by    VARCHAR(64) NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_merchant_status CHECK (status IN ('ACTIVE', 'DISABLED'))
);
ALTER TABLE ai_merchant ADD COLUMN IF NOT EXISTS tenant_id BIGINT;
ALTER TABLE ai_merchant DROP CONSTRAINT IF EXISTS ai_merchant_merchant_no_key;
ALTER TABLE ai_merchant DROP CONSTRAINT IF EXISTS ai_merchant_owner_user_id_key;
CREATE UNIQUE INDEX IF NOT EXISTS uk_merchant_tenant_no
    ON ai_merchant (tenant_id, merchant_no) WHERE tenant_id IS NOT NULL;
CREATE UNIQUE INDEX IF NOT EXISTS uk_merchant_tenant_owner
    ON ai_merchant (tenant_id, owner_user_id) WHERE tenant_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_merchant_status ON ai_merchant (status, merchant_no);

-- 客服商户授权：SUPPORT 只能查询这里明确授权的商户，ADMIN 不受该表限制。
CREATE TABLE IF NOT EXISTS ai_support_merchant_scope (
    support_user_id VARCHAR(64) NOT NULL,
    merchant_id     BIGINT      NOT NULL REFERENCES ai_merchant(id),
    enabled         BOOLEAN     NOT NULL DEFAULT TRUE,
    granted_by      VARCHAR(64) NOT NULL,
    granted_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (support_user_id, merchant_id)
);
CREATE INDEX IF NOT EXISTS idx_support_scope_merchant
    ON ai_support_merchant_scope (merchant_id, enabled);

-- 跨商户敏感只读查询审计。即使查询失败，也应尽力留下拒绝或失败记录。
CREATE TABLE IF NOT EXISTS ai_merchant_diagnosis_audit (
    id               BIGSERIAL PRIMARY KEY,
    request_id       VARCHAR(128) NOT NULL,
    tenant_id        BIGINT,
    operator_user_id VARCHAR(64)  NOT NULL,
    operator_role    VARCHAR(16)  NOT NULL,
    conversation_id  VARCHAR(64)  NOT NULL,
    skill_code       VARCHAR(64)  NOT NULL,
    skill_version    INTEGER,
    merchant_no      VARCHAR(64)  NOT NULL,
    month            VARCHAR(7)   NOT NULL,
    success          BOOLEAN      NOT NULL,
    outcome_code     VARCHAR(32),
    summary          TEXT,
    error_code       VARCHAR(64),
    error_message    TEXT,
    duration_ms      BIGINT       NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now()
);
ALTER TABLE ai_merchant_diagnosis_audit ADD COLUMN IF NOT EXISTS tenant_id BIGINT;
CREATE INDEX IF NOT EXISTS idx_merchant_diagnosis_operator
    ON ai_merchant_diagnosis_audit (operator_user_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_merchant_diagnosis_merchant
    ON ai_merchant_diagnosis_audit (merchant_no, created_at DESC);

-- 首个生产 Skill：商户额度未使用诊断。
INSERT INTO ai_skill
    (skill_code, name, description, runtime_status, created_by, updated_by)
VALUES
    ('merchant_quota_usage_diagnosis',
     '商户额度未使用诊断',
     '客服在明确授权的商户范围内查询本月报名、额度与交易使用情况。',
     'ACTIVE',
     'system',
     'system')
ON CONFLICT (skill_code) DO NOTHING;

INSERT INTO ai_skill_version
    (skill_id, version, status, workflow_type, manifest_json, manifest_checksum,
     published_by, published_at)
SELECT
    s.id,
    1,
    'PUBLISHED',
    'MERCHANT_QUOTA_DIAGNOSIS',
    $manifest${
      "routingDescription":"客服查询指定商户本月是否报名、是否分配额度以及额度是否发生使用，并解释未使用原因。",
      "examples":[
        "帮我查一下商户 M001 这个月报名了为什么没使用额度",
        "核对商户 M001 本月报名、额度和交易",
        "为什么这个商户有额度却没有扣减"
      ],
      "allowedRoles":["SUPPORT","ADMIN"],
      "allowedTools":["diagnose_merchant_quota_usage"],
      "systemInstruction":"先给诊断结论，再列出报名、额度和交易证据；只基于工具结果回答。"
    }$manifest$,
    encode(digest($manifest${
      "routingDescription":"客服查询指定商户本月是否报名、是否分配额度以及额度是否发生使用，并解释未使用原因。",
      "examples":[
        "帮我查一下商户 M001 这个月报名了为什么没使用额度",
        "核对商户 M001 本月报名、额度和交易",
        "为什么这个商户有额度却没有扣减"
      ],
      "allowedRoles":["SUPPORT","ADMIN"],
      "allowedTools":["diagnose_merchant_quota_usage"],
      "systemInstruction":"先给诊断结论，再列出报名、额度和交易证据；只基于工具结果回答。"
    }$manifest$, 'sha256'), 'hex'),
    'system',
    now()
FROM ai_skill s
WHERE s.skill_code = 'merchant_quota_usage_diagnosis'
ON CONFLICT (skill_id, version) DO NOTHING;

UPDATE ai_skill s
SET current_version_id = v.id,
    current_version = v.version,
    updated_at = now()
FROM ai_skill_version v
WHERE s.skill_code = 'merchant_quota_usage_diagnosis'
  AND v.skill_id = s.id
  AND v.version = 1
  AND v.status = 'PUBLISHED'
  AND (s.current_version_id IS NULL OR s.current_version_id = v.id);
