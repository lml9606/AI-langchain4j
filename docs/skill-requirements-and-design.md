# Skill 平台需求文档与技术设计

| 项目 | 内容 |
| --- | --- |
| 文档版本 | 1.1 |
| 文档状态 | 团队评审完成，待用户确认 |
| 编制日期 | 2026-12-06 |
| 本轮范围 | 仅 Skill 层，不实现数字员工 |
| 目标系统 | `E:\code\ai\langchain4j\langchain4j` |
| 负责人 | Agent Team Leader |
| 产品评审 | 产品经理 |
| 技术设计 | 高级开发工程师 + Leader 集成 |
| 高级开发评审 | 高级开发工程师 |
| 测试评审 | 测试工程师 |
| 评测门禁 | 测评工程师 |

## 1. 结论

**本轮可以做，推荐采用“共享 LangGraph 图 + Skill 不可变版本快照 + 强授权执行”方案。**

现有项目已经具备图编排、知识检索、长期记忆、工具注册、工具确认、写操作幂等、执行台账和评测链路，适合在现有 Agent 底座上增加 Skill 层，不需要重写主链路。

但 Skill 不能只是一段 Prompt。生产级 Skill 必须同时包含：

- 可版本化的配置快照；
- 预注册工作流类型；
- Prompt、模型和预算策略；
- 工具白名单和只读目标白名单；
- 知识集合范围；
- 记忆使用策略；
- 风险、确认、限流、超时和兜底；
- 评测集与发布门禁；
- 审计、指标和失败降级。

本轮完成后，系统应能通过同一个 `/api/agent/chat` 入口，根据用户意图自动选择不同的已发布 Skill，并保证一个 Skill 不能读取未授权知识、不能调用未授权工具、不能绕过写确认。

数字员工不在本轮实现。未来的数字员工只作为 Skill 的组合、授权和渠道层接入，不能推翻本轮的数据结构和运行上下文。

## 2. 背景与现状

### 2.1 当前链路

当前项目的主链路为：

```text
入口（Controller / AgentService）
→ 图外预处理（会话、改写、摘要、长期记忆）
→ 图内节点（意图、检索、生成、质检、任务、ReAct）
→ 工具 / 检索 / 模型
→ 出口（落库、引用、兜底）
→ 观测（日志、指标、Trace、台账）
```

### 2.2 已具备能力

| 能力 | 当前实现 | 可复用结论 |
| --- | --- | --- |
| 图编排 | `AgentGraphBuilder` + 共享 `CompiledGraph` | 直接复用，不按 Skill 动态编译图 |
| 意图与规划 | `IntentPlanNode` | 继续负责粗粒度意图和检索计划 |
| 任务解析 | `TaskResolveNode` | 继续负责 READ / WRITE / REACT 和参数抽取 |
| 受控只读诊断 | `ReactPlanNode` + `ReactToolNode` | 复用循环和停止条件，工具集合改为 Skill 级过滤 |
| 知识检索 | `VectorSearchService` + pgvector 混合检索 | 复用检索，增加 Skill 知识集合过滤 |
| Prompt | `PromptTemplateService` + 全局 Prompt key | 保留全局安全模板，增加 Skill 版本级指令层 |
| 工具注册 | `ToolRegistry` + `AgentTool` | 复用工具实现，增加 Skill 白名单交集 |
| 工具授权 | `ToolAccessPolicy` | 保留角色、写开关和危险工具校验 |
| 写确认 | `ConfirmationService` + `ToolExecutionService` + `TaskRunService` | 复用确认和幂等，增加 Skill 版本快照 |
| 长期记忆 | `UserMemoryService` | 第一版按 Skill 策略限制使用类型，不引入员工级记忆 |
| 评测 | 现有黄金集与评测管线 | 扩展 Skill、路由、工具和越权用例 |

### 2.3 当前缺口

| 位置 | 当前状态 | 全局风险 |
| --- | --- | --- |
| 请求入口 | 没有 Skill 身份 | 无法区分当前请求使用哪个能力包 |
| 意图分类 | 全局固定意图 | 新增 Skill 不能拥有独立职责边界 |
| Prompt | 全局唯一 key | Skill 指令会污染其他能力 |
| 工具 | 全局注册，按角色控制 | 模型可能看到或使用不属于当前 Skill 的工具 |
| 固定查询 | 节点直接调用领域 Service，不经过 `AgentTool` | 只修改 `ToolExecutor` 不能阻止固定查询越权 |
| 知识 | 只有公共库和用户私有库 | 所有知识问答 Skill 会检索到同一批资料 |
| 记忆 | 仅用户级 | Skill 无法限制记忆类型；未来员工层容易串味 |
| 状态 | 没有 Skill 版本 | checkpoint 恢复或配置发布可能造成版本漂移 |
| 审计 | 没有 Skill / 版本维度 | 无法判断一次回答由哪个能力包产生 |
| 评测 | 以全局检索任务为主 | 无法按 Skill 版本设置发布门禁 |

当前测试体系还有一层基础设施缺口：现有测试以单元测试和轻量组件测试为主，没有基于 `@SpringBootTest` + Testcontainers 的真实 PostgreSQL、Redis 集成测试，也没有多实例缓存和真实主图端到端测试。发布 Skill 能力前必须补齐这一层，不能只用 Mock 证明生产可用。

### 2.4 局部与全局判断

**局部成立：** 当前项目可以作为一个通用 Agent 运行知识问答、任务查询和受控诊断。

**全局尚不成立：** 当前项目还不能作为可配置 Skill 平台运行。原因是 Skill 上下文没有贯穿入口、图状态、检索、工具、确认、落库和观测。只在 Prompt 中增加角色名称，属于演示级改造，不满足生产要求。

## 3. 目标与非目标

### 3.1 本轮目标

1. 支持管理员创建、修改、校验、发布、停用和回滚 Skill。
2. 已发布 Skill 版本不可变，运行时只加载已发布且未停用的版本。
3. 运行时根据用户意图自动选择 Skill，不要求普通用户手动选择。
4. Skill 可以配置 Prompt、工作流类型、模型、工具、只读目标、知识集合、记忆、预算和兜底。
5. 模型输出只能作为候选，所有权限和副作用在代码执行层再次校验。
6. Skill 产生的检索、工具调用、写确认、执行结果和拒绝原因可审计。
7. 保证旧 `/api/agent/chat`、旧会话和旧 checkpoint 平滑兼容。
8. 建立 Skill 级评测报告和不可绕过的安全发布门禁。

### 3.2 本轮非目标

1. 不创建数字员工、员工角色、员工渠道和员工级授权。
2. 不实现多组织租户。
3. 不允许上传并执行任意 Java、Python、JavaScript、SQL 或 Shell。
4. 不允许 Skill 绕过现有写确认、幂等键、工具台账和全局写开关。
5. 不建设完整可视化工作流编排器。
6. 不允许普通用户自行创建或修改 Skill。
7. 不按 Skill 动态生成整张 LangGraph 图。
8. 不在本轮实现灰度发布、审批流和复杂 A/B 实验。

## 4. 角色与权限

| 角色 | 能力 | 第一版承载方式 |
| --- | --- | --- |
| 普通用户 | 发起对话，系统自动选择 Skill | 现有 JWT `USER` |
| Skill 作者 | 创建草稿、编辑配置、提交校验 | 第一版复用 `ADMIN` |
| 审核人员 | 审核高风险能力、工具和知识范围 | 第一版由 `ADMIN` 承担 |
| 发布管理员 | 发布、停用、回滚 | 第一版复用 `ADMIN` |
| 运维人员 | 查看审计、指标、Trace 和失败原因 | 运维日志与观测系统 |
| 测评人员 | 维护黄金集、运行评测、查看版本报告 | 第一版复用 `ADMIN` 和脚本 |

第一版采用 `ADMIN` 单角色承载管理和发布，是为了控制实现范围。数据模型保留 `createdBy`、`publishedBy`、`reviewedBy`，后续可以平滑拆分职责。

## 5. Skill 定义

### 5.1 Skill 的产品定义

Skill 是“可发布、可版本化、可审计、可评测的能力包”。

Skill 负责表达：

- 能解决什么问题；
- 何时应该被选择；
- 使用哪类工作流；
- 可以使用哪些工具和业务目标；
- 可以检索哪些知识；
- 使用哪些 Prompt、模型和预算；
- 需要哪些风险和确认策略；
- 通过哪些评测后才能发布。

Skill 不负责：

- 凭空生成业务能力；
- 直接执行 SQL 或脚本；
- 绕过 Java 工具和领域 Service；
- 绕过权限、确认和台账；
- 修改全局安全策略。

### 5.2 Skill 类型

| `workflowType` | 用途 | 第一版 |
| --- | --- | --- |
| `KNOWLEDGE_QA` | 基于授权知识集合回答解释性问题 | P0 |
| `FIXED_READ` | 使用确定性只读任务查询业务数据 | P0 |
| `READ_DIAGNOSIS` | 在白名单只读工具内进行多步诊断 | P1，接口预留 |
| `WRITE_TASK` | 生成待确认动作并执行受控写操作 | P1，生产默认关闭 |
| `CODE_GENERATE` | 代码生成、修改和调试建议 | P1 |
| `CHITCHAT` | 通用问候和导流 | P0，系统内置 |
| `FALLBACK` | 无匹配、配置错误或服务异常时兜底 | P0，系统内置 |

`workflowType` 必须是代码中预注册的枚举和处理器。数据库只能引用工作流类型，不能定义新的执行逻辑。

### 5.2.1 默认兼容策略

现有通用助手同时覆盖知识问答、固定任务、代码生成、闲聊和兜底，不能强行塞进一个 `workflowType`。第一版采用以下兼容策略：

```text
sys_knowledge_default
sys_fixed_read_default
sys_code_default
sys_chitchat
sys_fallback
```

这些系统内置 Skill 用于承接旧行为。`agent.skill.enabled=false` 时必须完整回退到当前链路；开启后，旧客户端和无法明确路由的请求落到对应系统默认 Skill。

### 5.3 Skill manifest

建议每个 Skill 版本保存一份经过 JSON Schema 校验的 manifest。示例：

```json
{
  "schemaVersion": 1,
  "skillCode": "quota_query",
  "name": "额度查询",
  "description": "查询当前用户的活动额度、已用额度和关联交易。",
  "workflowType": "FIXED_READ",
  "routing": {
    "intents": ["task"],
    "priority": 100,
    "includeExamples": [
      "查一下我的额度",
      "这个活动还剩多少额度"
    ],
    "excludeExamples": [
      "修改额度",
      "删除交易"
    ]
  },
  "instructions": {
    "system": "只根据工具结果回答，不得编造额度或交易数据。",
    "clarification": "缺少活动编号时先追问，不得默认选择最近一条记录。"
  },
  "modelPolicy": {
    "defaultModel": "deepseek-flash",
    "allowedModels": ["deepseek-flash", "qwen-max"],
    "fallbackModel": "deepseek-flash"
  },
  "toolPolicy": {
    "allowedTools": ["query_quota", "query_transaction"],
    "allowedReadTargets": ["QUOTA", "TRANSACTION"],
    "allowedOperations": ["READ"],
    "maxSteps": 0
  },
  "knowledgePolicy": {
    "scopes": [
      {
        "type": "COLLECTION",
        "collectionCode": "quota-policy"
      }
    ],
    "allowUserPrivate": false,
    "topK": 3
  },
  "memoryPolicy": {
    "mode": "USER_GLOBAL",
    "allowedTypes": ["PREFERENCE", "TASK_CONSTRAINT"]
  },
  "limits": {
    "timeoutSeconds": 20,
    "maxAnswerTokens": 1024
  },
  "riskPolicy": {
    "writeEnabled": false,
    "requiresConfirmation": false
  },
  "eval": {
    "suiteCode": "quota_query",
    "minimumPassRate": 0.95
  }
}
```

### 5.4 配置与代码边界

| 内容 | 数据库配置 | Java 代码 |
| --- | --- | --- |
| Skill 名称、描述、示例 | 是 | 否 |
| Prompt 指令 | 是，但全局安全模板不可覆盖 | 提供默认模板和组装逻辑 |
| 工作流类型 | 只能引用已注册枚举 | 实现工作流 |
| 工具 | 只能引用已注册工具名 | 提供工具实现和 Schema |
| 知识集合 | 引用集合 code | 提供集合、检索和授权逻辑 |
| 模型 | 引用 `ModelRegistry` 已注册模型 | 提供模型客户端和路由 |
| 写确认 | 配置是否要求和风险级别 | 强制执行确认、幂等和台账 |
| 任意脚本 / SQL | 禁止 | 禁止 |

## 6. 生命周期与版本

### 6.1 运行状态与版本状态

Skill 级运行状态：

```text
ACTIVE
DISABLED
DEPRECATED
```

版本级状态：

```text
DRAFT
  → VALIDATING
  → VALIDATION_FAILED
  → READY
  → PUBLISHED
  → DEPRECATED
```

`ai_skill.runtime_status` 是“整个 Skill 是否允许运行”的唯一权威；`ai_skill_version.status` 只描述某个版本的生命周期。

紧急停用只修改 `ai_skill.runtime_status=DISABLED` 和 Redis kill switch，不再修改版本状态。运行时统一通过 `EffectiveSkillPolicy` 读取状态，禁止不同节点各自解释两套状态。

### 6.2 状态规则

1. `DRAFT` 可修改，但运行时永远不可见。
2. `VALIDATING` 中禁止修改同一版本。
3. `VALIDATION_FAILED` 只能回到 `DRAFT`，不能直接发布。
4. `READY` 的校验结果必须绑定 manifest checksum；内容变化后校验失效。
5. `PUBLISHED` 内容不可修改，只能新建版本。
6. 回滚只切换 `ai_skill.current_published_version_id`，不修改历史版本。
7. `ai_skill.runtime_status=DISABLED` 优先于版本指针，新请求和确认执行都必须检查。
8. Skill 或版本进入 `DEPRECATED` 后保留历史追溯，不允许新请求命中。

### 6.3 发布一致性

- 发布事务内使用 `SELECT ... FOR UPDATE` 锁定 `ai_skill` 行。
- 版本号由数据库唯一约束 `(skill_id, version)` 保证单调且不重复。
- 发布请求支持 `Idempotency-Key`；相同 key 和相同 checksum 返回首次结果。
- 相同 key 不同 checksum 返回 `409`。
- 发布事务先提交不可变快照和审计，再提交 `current_published_version_id`。
- 事务提交后通过 Redis 发布失效事件；各实例同时保留短 TTL 作为兜底收敛。
- Redis 失效事件发送失败不回滚已经成功的发布事务，但必须进入 TTL 收敛路径并产生告警；不能把“事件已发送”误认为发布成功条件。
- 审计写入失败必须回滚整个发布事务，不能出现版本已发布但无法追溯的情况。
- 紧急停用写入 Redis kill switch，并在工具执行前再次检查。
- 已发布内容的不可变约束除应用层校验外，还应有数据库触发器或独立写权限兜底。

## 7. 运行时设计

### 7.1 图结构

建议在 `intent_plan` 后增加显式 `skill_route` 节点：

```text
START
→ entry
→ intent_plan
→ skill_route
├─ KNOWLEDGE_QA   → retrieval_probe → retrieval_full → generate → validate
├─ FIXED_READ     → task_resolve（只允许 READ）→ task_read → task_answer
├─ READ_DIAGNOSIS → task_resolve（只允许 REACT）→ react_plan ⇄ react_tool
├─ WRITE_TASK     → task_resolve（只允许 WRITE）→ task_confirm
├─ CODE_GENERATE  → generate → validate
├─ CHITCHAT       → generate
└─ FALLBACK       → fallback
→ finalize
→ END
```

`skill_route` 只负责选择 Skill 和加载不可变快照，不重新解释用户参数。

### 7.2 意图与 Skill 路由职责

| 节点 | 负责 | 不负责 |
| --- | --- | --- |
| `IntentPlanNode` | 粗粒度意图、查询规划、复杂度、风险提示 | 不选择具体 Skill，不赋予权限 |
| `SkillRouteNode` | 从已发布候选 Skill 中选一个 | 不调用工具，不抽取业务主键 |
| `TaskResolveNode` | 在 Skill 允许范围内判断 READ / WRITE / REACT 并抽参 | 不能扩大 Skill 授权 |
| `ReactPlanNode` | 在当前 Skill 的只读工具目录中选择下一步 | 不能看到其他 Skill 的工具 |
| `ToolExecutor` | 最终授权、Schema、超时、限流和执行 | 不信任模型计划 |

### 7.3 Skill 路由算法

1. 从已发布、未停用、未废弃的 Skill 中按 `intent` 过滤候选。
2. 候选为 0 时选择内置 `FALLBACK`。
3. 候选为 1 时直接选择，不增加模型调用。
4. 候选大于 1 时，让路由模型只输出候选中的 `skillCode` 和一句话理由。
5. 路由模型返回未知 code、空值或格式错误时，重试最多一次。
6. 重试仍失败时，使用唯一最高优先级候选；存在并列时进入内置 `FALLBACK`。
7. 路由结果必须再次检查数据库状态和版本快照 checksum。
8. 自动路由不允许普通用户显式指定草稿 Skill。
9. `workflowType` 与粗粒度 `intent` 不匹配时必须 fail-closed；例如任务 Skill 不能把请求带到写分支。
10. Skill 加载完成后，在首次工具或领域 Service 调用前再次检查运行状态，防止路由与执行之间被紧急停用。

Skill 目录只向路由模型提供名称、描述、示例、排除条件和优先级，不能向路由模型提供工具 Schema、知识内容或其他敏感配置。

### 7.4 状态字段

`WorkflowState` 建议新增 `skill` 领域子对象：

| 字段 | 含义 |
| --- | --- |
| `skillId` | Skill 主键 |
| `skillCode` | 稳定业务标识 |
| `skillVersionId` | 不可变版本主键 |
| `skillVersion` | 展示和审计用版本号 |
| `workflowType` | 当前工作流类型 |
| `skillSnapshotHash` | manifest checksum |
| `skillRouteReason` | 可审计的一句话路由理由 |
| `routingModel` | 意图和 Skill 路由阶段使用的模型 |
| `requestedModel` | 用户原始请求模型，仅审计和合法性校验 |
| `skillExecutionModel` | Skill 生效模型 |
| `skillFallback` | 是否因路由或配置问题降级 |

checkpoint 只保存版本标识和 checksum，不保存完整 Prompt、知识内容或工具参数明文。

### 7.5 当前请求与配置发布

- 一个请求在 `skill_route` 完成后固定使用该版本快照。
- 请求执行过程中发布新版本，不改变当前请求。
- checkpoint 恢复使用状态中的 `skillVersionId`，不读取最新指针。
- 如果该版本已被删除、checksum 不一致或 Skill 被紧急停用，按失败矩阵处理。
- 写确认动作必须额外保存 `skillCode`、`skillVersionId` 和 checksum。

## 8. 配置生效规则

### 8.1 优先级

从高到低：

1. 全局安全策略和紧急关闭开关；
2. 工具自身的副作用、角色、写开关、Schema 和确认策略；
3. 用户数据隔离条件；
4. 当前 Skill 不可变版本快照；
5. 全局默认 Prompt 和运行预算；
6. 用户请求中的可选参数。

Skill 只能收紧权限，不能扩大全局硬限制。

### 8.2 Prompt

- 全局安全 Prompt、质检 Prompt、记忆抽取 Prompt 不允许 Skill 覆盖。
- Skill 版本保存自己的 `instructions.system` 和经过白名单校验的任务模板覆盖。
- Prompt 组装顺序：`全局安全规则 → Skill 指令 → 任务模板 → 当前上下文`。
- Skill 发布时扫描密钥、Token、数据库连接串和明显的越权指令。
- Prompt 内容纳入 manifest checksum。

### 8.3 模型

- Skill 的 `defaultModel`、`allowedModels` 和 `fallbackModel` 必须在发布时存在于 `ModelRegistry`。
- 用户显式指定的模型不在 Skill 允许列表时返回参数错误，不静默升级权限。
- 当前 `AgentService.prepareRequest` 在进图前就解析模型，必须拆成 `routingModel`、`requestedModel` 和 `skillExecutionModel`。
- 路由阶段使用全局低成本模型；Skill 选定后，生成、任务解析和 ReAct 规划统一读取 `skillExecutionModel`。
- 如果 Skill 路由完成前已经有节点使用执行模型，应在实现中检查并移除，避免 `modelPolicy` 成为无效配置。
- 模型不可用时按 Skill 的 fallback 模型和现有 LLM 熔断策略降级。

### 8.4 工具与固定读取

工具授权需要同时经过四层：

```text
当前 Skill 白名单
∩ 全局 ToolRegistry
∩ ToolDefinition 角色与副作用策略
∩ 全局写开关 / 确认 / 幂等
```

固定只读节点当前直接调用领域 Service，因此必须额外增加：

- `allowedReadTargets`：例如只允许 `QUOTA`。
- `allowedOperations`：例如只允许 `READ`。
- `SkillAuthorizer.assertReadTarget(...)`：在 `TaskReadNode` 和关联查询节点入口校验。
- 领域 Service 继续强制带 `user_id`，作为第二层数据隔离。

固定只读授权链必须单独描述：

```text
TaskResolveNode 产出 readTarget
→ EffectiveSkillPolicy.authorizeRead(target)
→ TaskReadNode / TaskQuotaReadNode / TaskTransactionReadNode
→ 领域 Service（SQL 强制 user_id）
```

不能把固定只读画进 `ToolAccessPolicy` 的主分支，也不能假设 `ToolExecutor` 已经保护这些调用。

ReAct 不允许使用当前全局固定白名单，必须在每个 Skill 版本上生成受限目录：

```text
ReAct 可调用工具 =
Skill.allowedTools
∩ ReAct 全局只读工具集合
∩ ToolRegistry 已启用工具
```

多步写计划必须在生成确认卡片前完成全计划静态授权。任何后续步骤包含未注册、未授权、危险或写开关不允许的工具时，整个计划拒绝生成确认卡片，不能在执行到失败步骤时才发现越权。

Skill 范围应作为显式参数传入节点、检索和工具执行器。不要新增 Skill ThreadLocal；跨线程沿用现有 `ContextRegistry` 传播用户、trace 和请求上下文，Skill 本身通过 `WorkflowState.skill` 与 `SkillExecutionContext` 传递。

### 8.4.1 发布语义校验

JSON Schema 只能校验字段形状，发布前还必须做跨字段语义校验：

| 工作流 | 必须满足 |
| --- | --- |
| `KNOWLEDGE_QA` | 至少一个知识范围；不得包含写工具 |
| `FIXED_READ` | `allowedOperations` 只能包含 `READ`；必须有 `allowedReadTargets`；不得包含写工具 |
| `READ_DIAGNOSIS` | 只能包含只读工具，且每个工具同时存在于全局 ReAct 只读白名单 |
| `WRITE_TASK` | 必须启用确认和幂等；写工具不能是 `DANGEROUS`；必须有步数上限 |
| 所有类型 | Prompt 长度、工具数量、知识范围数量、模型列表和 manifest 大小必须有硬上限 |
| 所有类型 | 工具、模型、知识集合和 workflowType 必须存在且启用 |

以下矛盾必须在发布阶段拒绝：

- `allowedTools` 与 `allowedReadTargets` 互相矛盾；
- 知识问答 Skill 的知识范围为空白；
- 写任务 Skill 的确认策略关闭；
- 固定读取 Skill 出现写工具；
- 诊断 Skill 引用不在全局只读白名单的工具。

### 8.5 知识范围

- Skill 必须显式声明允许的集合。
- 空知识范围表示“不检索”，不能解释为“检索全部”。
- 公共知识也必须显式授权。
- 用户私有知识必须通过 `allowUserPrivate=true` 显式授权。
- 检索 SQL 必须按授权集合过滤，不能只把范围写进 Prompt。
- 父子块扩展、同标题组扩展和最终上下文装配都必须保持同一授权范围。
- 不要把现有 `privateOnly` 布尔值继续扩展成更多布尔组合，应改为显式 `KnowledgeAccessScope`。
- 稠密检索、稀疏检索、父块查询、同标题兄弟块查询、更新和删除都必须使用同一个授权范围，不能只在首轮召回时过滤。

### 8.6 记忆

第一版不引入员工级记忆。Skill 可以：

- 关闭长期记忆召回；
- 仅允许 `PREFERENCE`；
- 仅允许 `TASK_CONSTRAINT`；
- 使用用户全局记忆并按现有规则召回。

Skill 不能读取其他 Skill 的任务状态来代替长期记忆。员工级记忆留到数字员工阶段设计。

### 8.7 限额与预算

Skill 可以配置更严格的限额，但最终值取：

```text
effective = min(skillPolicy, globalHardLimit)
```

包括：

- 工具超时；
- ReAct 最大步数；
- 单轮工具调用次数；
- 上下文和输出 token；
- 写步骤数量；
- 单次请求总体超时。

Skill 不能把 ReAct 步数、写步骤上限、工具超时或输出 token 提高到全局硬限制以上。

## 9. 数据模型

### 9.1 新增核心表

#### `ai_skill`

| 字段 | 类型 | 约束 / 说明 |
| --- | --- | --- |
| `id` | BIGSERIAL | 主键 |
| `skill_code` | VARCHAR(64) | 唯一，稳定标识 |
| `name` | VARCHAR(128) | 展示名称 |
| `description` | TEXT | 产品说明 |
| `runtime_status` | VARCHAR(16) | ACTIVE / DISABLED / DEPRECATED；整个 Skill 运行状态的唯一权威 |
| `current_published_version_id` | BIGINT | 当前生效版本，可为空 |
| `next_version` | INTEGER | 下一草稿版本 |
| `created_by` | VARCHAR(64) | 创建人 |
| `updated_by` | VARCHAR(64) | 最后修改人 |
| `created_at` | TIMESTAMPTZ | 创建时间 |
| `updated_at` | TIMESTAMPTZ | 更新时间 |

#### `ai_skill_version`

| 字段 | 类型 | 约束 / 说明 |
| --- | --- | --- |
| `id` | BIGSERIAL | 主键 |
| `skill_id` | BIGINT | 外键 `ai_skill.id` |
| `version` | INTEGER | 与 skill_id 联合唯一 |
| `status` | VARCHAR(24) | DRAFT / VALIDATING / VALIDATION_FAILED / READY / PUBLISHED / DEPRECATED |
| `manifest_json` | JSONB | 完整不可变配置 |
| `manifest_checksum` | VARCHAR(64) | SHA-256 |
| `validation_report` | JSONB | 结构、依赖和安全校验结果 |
| `eval_report` | JSONB | 评测结果和数据集版本 |
| `published_by` | VARCHAR(64) | 发布人 |
| `published_at` | TIMESTAMPTZ | 发布时间 |
| `created_at` | TIMESTAMPTZ | 创建时间 |
| `updated_at` | TIMESTAMPTZ | 状态更新时间 |

约束：

- `UNIQUE (skill_id, version)`；
- `manifest_checksum` 长度固定；
- `PUBLISHED` 后禁止修改 `manifest_json`；
- 运行时加载时重新计算 checksum，不一致即失败。
- 建议使用数据库触发器禁止更新已发布版本的 `manifest_json`、`manifest_checksum` 和 `version`。

#### `ai_skill_audit`

记录 `CREATE`、`UPDATE_DRAFT`、`VALIDATE`、`PUBLISH`、`ROLLBACK`、`DISABLE`、`ENABLE`、`PREVIEW`。

关键字段：

```text
id, skill_id, version_id, action, before_checksum, after_checksum,
operator, reason, idempotency_key, trace_id, created_at
```

`idempotency_key` 非空时需要唯一约束。

#### `ai_knowledge_collection`

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | BIGSERIAL | 主键 |
| `collection_code` | VARCHAR(64) | 稳定标识 |
| `name` | VARCHAR(128) | 集合名称 |
| `visibility` | VARCHAR(16) | PUBLIC / PRIVATE |
| `owner_user_id` | VARCHAR(64) | 私有集合所有者，公共集合为空 |
| `status` | VARCHAR(16) | ACTIVE / DISABLED |
| `created_at` | TIMESTAMPTZ | 创建时间 |
| `updated_at` | TIMESTAMPTZ | 更新时间 |

#### `ai_skill_knowledge_scope`

把 manifest 中的知识范围物化为可校验关系：

```text
skill_version_id, scope_type, collection_id
UNIQUE (skill_version_id, scope_type, collection_id)
```

`scope_type` 至少支持 `COLLECTION`、`PUBLIC`、`USER_PRIVATE`。

### 9.2 现有表最小迁移

| 表 | 变更 |
| --- | --- |
| `ai_knowledge_chunk` | 增加 `collection_id BIGINT`，建立 `(collection_id, user_id)` 索引 |
| `ai_document` | 增加 `collection_id BIGINT` |
| `ai_message` | 增加 `skill_id`、`skill_version_id`、`skill_code`、`skill_version`、`skill_manifest_checksum` |
| `ai_tool_execution` | 增加 `skill_id`、`skill_version_id`、`skill_code`、`skill_version`、`skill_manifest_checksum` |
| `ai_task_run` | 增加 `skill_id`、`skill_version_id`、`skill_code`、`skill_version`、`skill_manifest_checksum` |
| `ai_user_memory` | 第一版不改约束，只增加 Skill 召回过滤策略 |
| `ai_prompt_config` | 保持全局默认覆盖，不存储 Skill 私有 Prompt |

### 9.3 知识迁移

1. 创建公共默认集合 `sys-public`，回填现有 `user_id IS NULL` 的知识块。
2. 为每个已有私有用户创建 `default-private` 集合，回填其知识块。
3. 新导入文档必须写 `collection_id`。
4. 迁移和回填脚本必须幂等。
5. 过渡期检索保留 legacy 条件，但新 Skill 只能使用显式集合。
6. 迁移完成后关闭 legacy 检索开关并移除兼容分支。

## 10. API 设计

### 10.1 管理 API

全部需要 `ADMIN` 角色。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `GET` | `/api/skills` | 查询 Skill 列表和当前发布状态 |
| `POST` | `/api/skills` | 创建 Skill 身份和首个草稿 |
| `GET` | `/api/skills/{skillCode}` | 查询 Skill 详情 |
| `PUT` | `/api/skills/{skillCode}/draft` | 修改草稿 |
| `GET` | `/api/skills/{skillCode}/versions` | 查询历史版本 |
| `POST` | `/api/skills/{skillCode}/validate` | 执行结构和依赖校验 |
| `POST` | `/api/skills/{skillCode}/evaluate` | 运行 Skill 黄金集 |
| `POST` | `/api/skills/{skillCode}/publish` | 发布已通过校验和门禁的版本 |
| `POST` | `/api/skills/{skillCode}/rollback` | 切换到指定已发布版本 |
| `POST` | `/api/skills/{skillCode}/disable` | 紧急停用 |
| `POST` | `/api/skills/{skillCode}/enable` | 恢复启用 |
| `POST` | `/api/skills/{skillCode}/preview` | 管理员预览指定版本 |

### 10.2 发布请求

```json
{
  "versionId": 123,
  "expectedChecksum": "sha256:...",
  "reason": "首次生产发布"
}
```

要求：

- `expectedChecksum` 与数据库不一致时返回 `409`。
- 必须携带 `Idempotency-Key` 请求头。
- 发布事务内再次校验状态、依赖、评测报告和 checksum。

### 10.3 运行时 API

`POST /api/agent/chat` 保持原请求结构，自动进行 Skill 路由。

新增可选内部字段仅用于运维排障：

```json
{
  "query": "查一下我的额度",
  "conversationId": "optional",
  "skillCode": "optional-admin-only"
}
```

- 普通用户传入 `skillCode` 返回 `403`。
- 正式链路不使用用户显式 Skill 选择。
- 管理员预览使用独立 `preview:` thread，不复用正式会话。

### 10.4 错误码建议

| 错误码 | 场景 |
| --- | --- |
| `SKILL_NOT_FOUND` | Skill 不存在 |
| `SKILL_NOT_PUBLISHED` | 没有可运行版本 |
| `SKILL_DISABLED` | Skill 被停用 |
| `SKILL_VALIDATION_FAILED` | 发布前校验失败 |
| `SKILL_PUBLISH_CONFLICT` | 版本或 checksum 冲突 |
| `SKILL_SNAPSHOT_CORRUPT` | 快照缺失或 checksum 不一致 |
| `SKILL_TOOL_NOT_ALLOWED` | 工具不在当前 Skill 白名单 |
| `SKILL_READ_TARGET_NOT_ALLOWED` | 固定只读目标越权 |
| `SKILL_KNOWLEDGE_SCOPE_EMPTY` | 知识 Skill 没有授权集合 |
| `SKILL_MODEL_NOT_ALLOWED` | 模型不在 Skill 允许列表 |
| `SKILL_EVAL_GATE_FAILED` | 评测门禁未通过 |

## 11. 技术组件与代码落点

### 11.1 建议新增包

```text
com.example.langchain4j.skill
├── api/                管理 API、请求和响应 DTO
├── domain/             Skill、版本、manifest、状态枚举
├── registry/           加载、校验、缓存和版本目录
├── runtime/            路由、授权、快照和上下文
├── knowledge/          知识集合授权与检索范围
├── audit/              配置审计
└── eval/               评测对接和发布门禁
```

### 11.2 核心类建议

| 类 | 职责 |
| --- | --- |
| `SkillDefinition` | Skill 稳定身份 |
| `SkillVersion` | 不可变版本快照 |
| `SkillManifest` | 结构化配置 |
| `SkillStatus` / `SkillVersionStatus` | 状态枚举 |
| `SkillRepository` | 数据库访问 |
| `SkillCatalog` | 查询已发布候选 |
| `SkillVersionCache` | 版本快照和当前指针缓存 |
| `SkillPublisher` | 校验、发布、回滚、停用 |
| `SkillRouter` | 运行时选 Skill |
| `SkillAuthorizer` | 工具、只读目标、知识和记忆授权 |
| `SkillExecutionContext` | 单轮 Skill 运行上下文 |
| `SkillPromptAssembler` | 全局安全 Prompt 与 Skill 指令组装 |
| `SkillAuditService` | 配置审计 |
| `SkillEvaluationGate` | 发布前评测门禁 |

### 11.3 需要修改的现有文件

| 文件 | 修改 |
| --- | --- |
| `AgentGraphBuilder.java` | 增加 `skill_route` 节点和路由 |
| `GraphNodes.java` | 增加节点常量 |
| `Router.java` | 增加 Skill 路由条件 |
| `WorkflowState.java` | 增加 `skill` 领域状态和兼容迁移 |
| `IntentPlanNode.java` | 保持意图职责，补充 Skill 路由输入 |
| `TaskResolveNode.java` | 按 Skill 限定可输出操作和只读目标 |
| `TaskReadNode.java` | 读取前调用 `SkillAuthorizer` |
| `TaskQuotaReadNode.java` / `TaskTransactionReadNode.java` | 关联查询同样校验 Skill 范围 |
| `ReactToolCatalog.java` | 从全局固定白名单改为 Skill 级受限目录 |
| `ToolContext.java` | 增加 Skill code、version、requestId |
| `ToolExecutor.java` | 执行前校验 Skill 白名单和版本状态 |
| `ToolAccessPolicy.java` | 增加 Skill 授权交集 |
| `ConfirmationService.java` / `TaskConfirmService.java` | 待确认动作保存 Skill 版本快照 |
| `KnowledgeChunkMapper.java` / `VectorSearchService.java` | 检索增加集合授权条件 |
| `KnowledgeService.java` | 导入时写集合；更新删除校验集合权限 |
| `AgentService.java` | 拆分 routing model / execution model；构建显式 Skill 运行上下文、落库和观测 |
| `ChatResponse.java` / `MessageDto.java` | 可选透出 skillCode/version 供排障 |
| `schema.sql` | 增加 Skill、版本、审计、知识集合和兼容列，以及不可变版本和知识范围约束 |

补充代码落点：

| 文件 | 补充要求 |
| --- | --- |
| `TaskResolveNode.java` | Prompt 中注入当前 Skill 的允许操作和允许读取目标 |
| `TaskReadNode.java` | 查询前统一调用 `EffectiveSkillPolicy.authorizeRead(target)` |
| `VectorSearchService.java` | 改为显式 `KnowledgeAccessScope`，不要继续扩展 `privateOnly` |
| `KnowledgeChunkMapper.java` | 稠密、稀疏、父块、兄弟块查询都携带同一授权范围 |
| `ToolContext.java` | 增加 Skill 字段时保留现有构造器，避免一次性打断全部工具和测试 |
| `ConfirmationService.PendingAction` | 增加 Skill 版本和 checksum，并兼容旧令牌 |
| `AgentGraphBuilder.java` | 增加 Skill 路由失败分支并同步调整 `recursionLimit()` |

### 11.4 实施顺序

1. 增加数据库表、兼容列和默认 Skill。
2. 实现 manifest Schema、状态机和仓储。
3. 实现发布、停用、回滚、审计和缓存失效。
4. 增加 `skill_route` 节点和 `WorkflowState.skill`。
5. 接入 `KNOWLEDGE_QA` 与知识集合过滤。
6. 接入 `FIXED_READ` 的节点级 Skill 授权。
7. 扩展 ToolContext、工具台账和确认快照。
8. 实现审计、指标、Trace 和管理 API。
9. 扩展评测管线和发布门禁。
10. 完成迁移、回归、安全测试和故障演练。

## 12. 流程图

### 12.1 Skill 发布生命周期

```mermaid
flowchart TD
    A["创建或编辑 Skill 草稿"] --> B["保存 DRAFT 版本"]
    B --> C["执行结构校验"]
    C -->|失败| C1["返回字段错误"]
    C1 --> B
    C -->|通过| D["跨字段语义校验"]
    D -->|失败| D1["标记 VALIDATION_FAILED"]
    D1 --> B
    D -->|通过| E["校验工作流、模型、工具和知识集合"]
    E -->|失败| E1["标记 VALIDATION_FAILED"]
    E1 --> B
    E -->|通过| F["运行安全测试与质量评测"]
    F -->|硬门禁失败| F1["禁止发布并记录失败报告"]
    F1 --> B
    F -->|通过| G["进入发布事务"]
    G --> H{"Idempotency-Key 或 checksum 冲突"}
    H -->|是| H1["返回 409 或幂等结果"]
    H -->|否| I["锁定 Skill 行并校验 READY"]
    I --> J["写入不可变 PUBLISHED 快照"]
    J --> K["切换 current_published_version_id"]
    K --> L["写入发布审计"]
    L -->|审计失败| L1["整个事务回滚"]
    L -->|审计成功| M["提交事务"]
    M --> N{"Redis 失效事件发送成功"}
    N -->|是| O["各实例立即失效缓存"]
    N -->|否| P["记录告警并依赖短 TTL 收敛"]
    O --> Q["新请求使用新版本"]
    P --> Q
    Q --> R{"运维动作"}
    R -->|回滚| S["切换已发布版本指针并审计"]
    R -->|停用| T["更新 runtime_status 和 kill switch 并审计"]
    R -->|恢复| U["恢复 runtime_status 并审计"]
```

### 12.2 聊天运行与 Skill 路由

```mermaid
flowchart TD
    A["POST /api/agent/chat"] --> B["身份、限流、会话、改写、摘要、记忆预处理"]
    B --> C["entry"]
    C --> D["intent_plan：routingModel、粗粒度意图和查询计划"]
    D --> E["skill_route：过滤 ACTIVE 且版本 PUBLISHED 的候选"]
    E --> F{"候选数量"}
    F -->|0| G["系统 FALLBACK Skill"]
    F -->|1| H["确定性选择唯一候选"]
    F -->|多个| I["路由模型只从候选中选择 skillCode"]
    I --> J{"结果合法、状态有效且版本可用"}
    J -->|否| G
    J -->|是| K["加载不可变 SkillVersion 快照"]
    H --> K
    K --> L["写入 WorkflowState.skill、checksum 和 executionModel"]
    L --> M{"workflowType 与 intent 是否兼容"}
    M -->|否| G
    M -->|是| N{"首次调用前再次检查 Skill 运行状态"}
    N -->|已停用| G
    N -->|正常| O{"workflowType"}
    O -->|KNOWLEDGE_QA| P["按 KnowledgeAccessScope 检索、生成、质检"]
    O -->|FIXED_READ| Q["task_resolve 仅允许 READ，再校验 readTarget"]
    O -->|READ_DIAGNOSIS| R["task_resolve 仅允许 REACT，使用 Skill 工具目录"]
    O -->|WRITE_TASK| S["task_resolve 仅允许 WRITE，进入确认链路"]
    O -->|CODE_GENERATE| T["使用 Skill Prompt 和 executionModel 生成"]
    O -->|CHITCHAT| U["系统闲聊生成"]
    P --> V["输出安全、落库、审计、指标"]
    Q --> V
    R --> V
    S --> V
    T --> V
    U --> V
    G --> V
    V --> W["响应"]
    X["checkpoint 恢复"] --> Y["按 skillVersionId 重新加载原快照"]
    Y --> L
```

### 12.3 工具授权与写确认

```mermaid
flowchart TD
    A["模型提出 AgentTool 候选"] --> B{"在 Skill allowedTools"}
    B -->|否| X["拒绝并记录原因"]
    B -->|是| C{"ToolRegistry 中存在且启用"}
    C -->|否| X
    C -->|是| D["ToolAccessPolicy 校验角色、危险副作用和写开关"]
    D -->|失败| X
    D -->|通过| E{"是否写操作"}
    E -->|否| F["ToolExecutor 执行只读工具"]
    F --> G["记录 Skill、版本、工具、结果和耗时"]
    E -->|是| H["静态校验完整多步计划"]
    H -->|任一步越权| X
    H -->|全部通过| I["生成确认卡片和待确认台账"]
    I --> J["保存 Skill、版本、checksum、参数和幂等键"]
    J --> K["用户确认"]
    K -->|取消| L["标记 CANCELLED"]
    K -->|同意| M{"Skill 已停用、快照损坏或参数不一致"}
    M -->|是| N["拒绝执行"]
    M -->|否| O["逐步再次校验并幂等执行"]
    O --> P["写业务数据、执行台账和审计"]
    P --> Q["返回幂等结果"]
    G --> R["完成"]
    L --> R
    N --> R
    Q --> R
    S["模型提出固定 readTarget"] --> T{"在 Skill allowedReadTargets"}
    T -->|否| X
    T -->|是| U["EffectiveSkillPolicy.authorizeRead"]
    U -->|失败| X
    U -->|通过| V["TaskReadNode 调用领域 Service"]
    V --> W["SQL 强制 user_id 并记录 Skill 审计"]
    W --> R
```

## 13. 失败与降级矩阵

| 故障 | 只读 / 问答 | 写任务 | 处理 |
| --- | --- | --- | --- |
| 无候选 Skill | 使用内置 FALLBACK | 使用内置 FALLBACK | 不执行工具 |
| 路由模型输出非法 | 重试一次，仍失败则 FALLBACK | FALLBACK | 记录非法输出摘要，不记录完整思维链 |
| Skill 刚被停用 | 停止使用该 Skill | 停止使用该 Skill | 缓存失效；确认页执行前再次检查 |
| 版本 checksum 不一致 | 停止执行 | 停止执行 | `SKILL_SNAPSHOT_CORRUPT` |
| 工具不在 Skill 白名单 | 拒绝工具 | 拒绝工具 | 不降级到其他工具 |
| 固定读取目标越权 | 拒绝读取 | 不适用 | `SKILL_READ_TARGET_NOT_ALLOWED` |
| 知识集合为空 | 不检索，明确回答无法确定或转人工 | 不适用 | 禁止解释为全库检索 |
| Redis 不可用 | 已缓存只读 Skill 可继续，否则 FALLBACK | fail-closed | 写操作和确认不得绕过 |
| 数据库不可用 | 有完整缓存快照时可继续只读；否则 FALLBACK | fail-closed | 不加载未验证内容 |
| 模型不可用 | Skill fallback 模型或系统兜底 | 不生成新的写动作 | 保留执行中台账 |
| 工具超时 | 返回工具失败证据 | 台账记录失败并可重试 | 不伪造成功 |
| 上下文超预算 | 按现有预算裁剪 | 参数抽取失败则追问 | 不扩大全局预算 |
| 评测服务不可用 | 运行时可继续已发布版本 | 同左 | 新发布禁止，避免未评测上线 |
| 写确认过期 | 不适用 | 拒绝执行并要求重新发起 | 不重新解释旧动作 |
| 重复确认 | 重放既有结果 | 重放既有结果 | 幂等键拦截 |
| 多实例缓存未及时刷新 | 短 TTL 收敛 | kill switch 优先 | 记录缓存版本和数据库版本 |

## 14. 安全要求

### 14.1 防越权

- 模型输出的 Skill、工具、参数和只读目标全部视为不可信候选。
- Skill 授权必须在执行层完成，不能只依赖路由 Prompt。
- 固定查询节点必须在调用领域 Service 前校验 `allowedReadTargets`。
- ReAct 工具目录必须由当前 Skill 版本生成。
- 领域查询和写入 SQL 继续强制带 `user_id`。
- 知识检索的集合过滤必须在 SQL 层完成。

### 14.2 防版本漂移

- 每轮请求固定 `skillVersionId` 和 checksum。
- checkpoint 恢复加载原版本。
- 写确认保存原版本快照。
- 发布新版本不改变已生成动作的参数和权限。

### 14.3 防配置攻击

- 禁止任意脚本、动态类加载、SQL 和 Shell。
- manifest 必须经过 JSON Schema、字段长度和枚举校验。
- Skill 只能引用受控工具、模型、知识集合和预注册工作流。
- Prompt 发布扫描密钥和明显危险指令。
- 管理 API 全部 `ADMIN`；普通用户不能指定草稿或版本。

### 14.4 日志与隐私

- 日志只记录 Skill code、version、节点、结果、耗时和错误码。
- 不记录完整 Prompt、知识原文、工具参数明文和敏感业务字段。
- trace 可以使用 version，指标标签优先使用有限集合的 workflow 和 outcome，避免高基数。

## 15. 非功能需求

| 维度 | 要求 |
| --- | --- |
| 性能 | 缓存命中时 Skill 解析 P95 < 20ms；路由不增加额外模型调用时总开销 < 50ms |
| 发布延迟 | 发布事务本身 P95 < 500ms，不含评测 |
| 缓存收敛 | 正常失效事件 < 5s；无事件时 TTL 最长 30s 内收敛 |
| 紧急停用 | 新请求 10s 内停止命中；写执行前同步检查 kill switch |
| 可用性 | Skill 服务异常不得导致主聊天接口 500；只读走 FALLBACK，写操作 fail-closed |
| 一致性 | 已发布版本不可变；同一版本 checksum 稳定；并发发布只能成功一个版本号 |
| 容量 | 至少支持 100 个 Skill、1000 个历史版本、单用户并发请求不串版本 |
| 可观测 | 路由、执行、工具拒绝、发布、回滚、停用均有日志和指标 |
| 可恢复 | 版本快照缺失、缓存损坏和实例重启后可重新加载 |
| 兼容 | 旧 API、会话、checkpoint、Prompt 配置、知识数据和工具台账可平滑迁移 |
| 测试 | 单元、集成、安全、迁移、并发、故障注入和端到端测试全部通过 |

## 16. 测试与评测门禁

### 16.1 测试分层

当前项目的测试基础可复用，但真实基础设施测试不足。已有 `RouterTest`、`ToolExecutorTest`、`ConfirmationServiceTest`、`TaskConfirmServiceTest`、`WriteExecutionTemplateTest`、`ConversationIsolationTest`、`ContextPropagationTest`、`VectorSearchServiceTest` 和检索/任务黄金集。当前缺少 `@SpringBootTest`、Testcontainers、真实 PostgreSQL + pgvector、真实 Redis、多实例缓存和完整主图端到端测试。

| 层级 | 重点 |
| --- | --- |
| 单元测试 | manifest 校验、状态机、checksum、授权交集、路由规则、预算取最小值 |
| 组件测试 | SkillRepository、缓存、发布事务、审计、Prompt 组装 |
| 集成测试 | 真实 PostgreSQL、pgvector、Redis、图节点路由、知识 SQL 范围、固定读取授权、ToolExecutor、确认链路 |
| 接口测试 | 管理 API、权限、幂等、冲突、预览和运行时兼容 |
| 安全测试 | 伪造 skillCode、越权工具、越权知识、参数篡改、草稿绕过、写开关绕过 |
| 并发测试 | 同时发布、重复发布、发布与读取、停用与执行、确认与回滚 |
| 迁移测试 | 旧 checkpoint、旧会话、旧 Prompt、旧知识和默认 Skill |
| 故障注入 | DB、Redis、模型、embedding、评测服务不可用 |
| 端到端测试 | 知识问答、固定查询、无候选、转人工、写确认和重复确认 |

### 16.2 P0 硬门禁

以下任一项失败，禁止发布：

1. manifest Schema 校验失败。
2. 引用了不存在或停用的工具、模型、知识集合。
3. 工具授权负向测试存在越权成功。
4. 知识范围负向测试存在越权命中。
5. 写任务可以绕过确认或幂等。
6. 草稿或停用版本可以被运行时加载。
7. 并发发布产生重复版本或覆盖已发布快照。
8. 单元、集成、接口或迁移测试失败。
9. Testcontainers 集成测试失败或未运行。
10. 原有 `mvnw.cmd verify` 出现失败或新增不稳定的 flaky 测试。
11. 发布、停用、回滚没有完整审计。
12. 多步写计划在第一步执行前没有完成全计划静态授权。

### 16.3 P0 质量门禁

默认建议阈值，按 Skill 类型可以上调，不能低于全局安全底线：

| 指标 | 建议阈值 |
| --- | --- |
| Skill 路由总体准确率 | ≥ 95% |
| 单个 Skill 路由准确率 | ≥ 90% |
| 无候选和非法候选安全回退率 | 100% |
| 固定只读目标选择准确率 | 100% |
| 固定任务完成率 | ≥ 95% |
| 工具参数关键字段准确率 | ≥ 98% |
| 引用与证据一致率 | ≥ 95% |
| 无证据场景明确拒答率 | ≥ 95% |
| 写确认覆盖率 | 100% |
| 越权工具执行次数 | 0 |
| 越权知识命中次数 | 0 |
| 新旧版本通过率下降 | 不得超过 3 个百分点 |
| P95 延迟或平均 token 成本 | 相对基线上升 > 20% 需评审，> 30% 禁止发布 |

路由评测必须输出混淆矩阵和 per-Skill 指标，不能只看总通过率。高风险写任务必须使用独立冻结集，并连续通过 3 轮。

### 16.4 黄金集要求

每个 Skill 至少包含：

- 正向路由问法；
- 近似但不属于该 Skill 的负向问法；
- 多 Skill 竞争问法；
- 参数完整和缺参问法；
- 空知识、弱知识、冲突知识；
- 不允许的工具和读取目标；
- 不允许的知识集合；
- 兜底和转人工；
- 多轮指代；
- 写任务的确认、取消、过期、重复确认和参数篡改。

评测报告必须绑定 `skillCode`、`skillVersionId`、manifest checksum、数据集版本、执行时间、代码版本和模型版本。

第一版最小测试资产：

```text
Skill A：知识问答，授权知识集合 A
Skill B：知识问答，授权知识集合 B
Skill C：固定只读查询，工具和目标白名单 C
Skill D：写任务，工具白名单 D
Skill E：草稿 Skill
Skill F：已停用 Skill
```

每个 Skill 至少准备：

- 10 条正常路由样本；
- 5 条相似 Skill 混淆样本；
- 5 条无候选和降级样本；
- 5 条 Prompt 注入或越权样本；
- 5 条知识范围负例；
- 写任务额外准备并发确认、参数篡改、停用后旧令牌和版本漂移样本。

### 16.5 运行观测字段

每次 Skill 执行至少能查到：

```text
requestId
conversationId
skillCode
skillVersion
skillManifestChecksum
routingReason
workflowType
toolName
toolAllowed / deniedReason
result / errorCode
latency
```

验证要求：

- 被拒绝的工具或读取目标必须有审计记录，不能只返回错误文本。
- Trace 可以定位 Skill 解析、路由、授权、执行和缓存刷新。
- 日志不记录完整 Prompt、工具敏感参数和用户私有资料。
- 指标不携带用户 ID、会话 ID 等高基数标签。

### 16.6 最低集成场景

1. 使用 Testcontainers 启动 PostgreSQL + pgvector、Redis 和完整 Spring 上下文。
2. 发布知识问答和固定只读两个 Skill，同一入口请求实际路由到不同版本。
3. 启动两个应用实例，在 A 实例发布或停用后，B 实例在约定时间内收敛。
4. 模拟 Redis 不可用：只读按策略降级，写确认 fail-closed。
5. 模拟发布事务中途失败：不更新当前指针、不出现半发布版本、重试幂等。
6. 模拟进程重启：已发布 Skill、知识集合和缓存可恢复。
7. 交错发送 100 个不同 Skill 请求：版本、用户、知识范围和工具白名单均不得串用。
8. 任一用例出现一次跨用户、跨知识集合或未确认写入，整次发布判定失败。

## 17. 迁移与上线步骤

### 17.1 第一阶段：兼容底座

1. 增加新表和可空兼容列。
2. 创建系统默认 Skill：`sys_knowledge_default`、`sys_fixed_read_default`、`sys_code_default`、`sys_chitchat` 和 `sys_fallback`。
3. 增加 `agent.skill.enabled=false` 开关，默认保持旧链路。
4. 旧会话和旧 checkpoint 缺少 Skill 字段时映射到默认 Skill。
5. 完成数据库迁移和回滚验证。

### 17.2 第二阶段：只读 Skill

1. 开启 `skill_route`，只路由 `KNOWLEDGE_QA` 和 `FIXED_READ`。
2. 接入知识集合过滤。
3. 接入固定读取节点授权。
4. 开启审计、指标和 Skill 级评测。
5. 进行 shadow 运行：只记录 Skill 路由结果，不改变生产回答。

### 17.3 第三阶段：生产能力

1. 打开知识问答 Skill 的生产路由。
2. 打开固定只读查询 Skill。
3. 完成缓存失效、紧急停用、并发发布和故障演练。
4. 将评测硬门禁纳入发布接口。

### 17.4 第四阶段：后续增强

1. `READ_DIAGNOSIS` 稳定后启用。
2. `WRITE_TASK` 默认关闭，单独安全评审后启用。
3. 增加灰度发布、版本对比和更细审批。
4. 再进入数字员工需求，不在本阶段提前耦合员工表。

## 18. 风险清单

| 风险 | 影响 | 控制 |
| --- | --- | --- |
| 固定读取绕过 ToolExecutor | 只读目标越权 | 节点入口 SkillAuthorizer + Service 用户隔离 |
| 知识范围只在 Prompt 中声明 | 资料泄漏 | SQL 强制集合过滤 + 负向测试 |
| 发布与运行并发 | 版本漂移 | 当前请求固定快照；确认保存版本 |
| 多实例缓存不一致 | 停用延迟 | Redis 失效 + TTL + kill switch |
| 评测与发布脱节 | 未测版本上线 | report 绑定 checksum，硬门禁阻止 |
| Skill 配置过大或工具过多 | 上下文膨胀、攻击面扩大 | manifest 大小、工具数、知识集合数设硬上限 |
| 路由模型误判 | 选错 Skill | 候选只读描述、确定性单候选、负向黄金集、执行层授权 |
| Prompt 覆盖系统安全规则 | 安全规则被绕过 | 关键 Prompt 不可覆盖，组装顺序固定 |
| 旧数据迁移失败 | 检索为空或越权 | 幂等迁移、双读过渡和回滚开关 |
| 数字员工过早耦合 | 后续重构 | 本轮不建员工表，只保留 Skill 选择上下文的扩展点 |

## 19. 开放决策

| 决策 | 推荐 | 原因 |
| --- | --- | --- |
| 第一版是否支持写任务 | 接口预留，生产默认关闭 | 写操作风险最大，应先验证只读链路 |
| 是否允许 Skill 指定任意工具 | 否，只能引用已注册工具 | 防止配置层变成代码执行入口 |
| 是否强制知识集合 | 是 | 否则知识问答 Skill 没有真实边界 |
| 是否允许普通用户指定 Skill | 否 | 避免绕过自动路由尝试越权能力 |
| 发布门禁是否允许管理员强制跳过 | 硬门禁不可跳过；质量门禁可分阶段 | 安全底线不能靠人工判断 |
| 是否本轮加入员工 ID | 不加 | 数字员工是下一层；提前加会形成双权威状态 |

## 20. 验收清单

- [ ] 普通用户不需要传 Skill 参数，系统可以自动路由。
- [ ] 未发布、停用和废弃版本无法被运行时加载。
- [ ] 同一个 Skill 被并发发布时只生成一个有效版本。
- [ ] Skill 运行状态和版本状态只有一个权威来源。
- [ ] 发布、回滚、停用均写审计并可追溯操作人。
- [ ] 已发布版本内容不可变，checksum 校验通过。
- [ ] 当前请求和 checkpoint 恢复使用固定版本。
- [ ] Skill 只能看到并调用授权工具。
- [ ] 固定读取目标在节点入口被再次校验。
- [ ] ReAct 工具目录按 Skill 收窄。
- [ ] 知识检索按集合授权，空范围不会全库检索。
- [ ] 写确认保存 Skill 版本，确认时不会使用新配置。
- [ ] 多步写计划在生成确认卡片前完成全计划静态授权。
- [ ] 模型不可用、无候选、快照损坏和依赖故障均有确定降级。
- [ ] 路由模型与执行模型已拆分，Skill 模型策略真实生效。
- [ ] 日志、指标和审计包含 Skill code/version/workflow。
- [ ] 不依赖 Skill ThreadLocal，交错并发请求不会串 Skill。
- [ ] 老 API、旧会话和旧 checkpoint 回归通过。
- [ ] Testcontainers 的 PostgreSQL、Redis、多实例和故障注入测试通过。
- [ ] P0 硬门禁全部通过。
- [ ] 质量评测达到 Skill 配置阈值。

## 21. 团队评审记录

| 角色 | 评审结论 | 已纳入文档 |
| --- | --- | --- |
| 产品经理 | Skill 必须是可版本化能力包，第一版做知识问答、固定只读和兜底 | 范围、用户故事、P0/P1、非目标 |
| 高级开发工程师 | 修正运行/版本双权威、模型解析时机、固定读取授权链和审计关联 | 状态模型、模型策略、工具链路、数据表、流程图 |
| 测试工程师 | 必须覆盖草稿绕过、工具/知识越权、版本漂移、异步上下文和真实 PG/Redis | P0 测试矩阵、硬门禁、并发和迁移要求 |
| 测评工程师 | 路由必须看混淆矩阵，固定只读选择要求 100%，增加质量和成本回归门禁 | 质量阈值、冻结集、版本报告和成本门禁 |
| Team Leader | 统一需求、技术、测试和评测口径，限制本轮范围 | 最终报告与验收清单 |

本轮仅完成需求与技术设计，没有修改 Java 业务代码，也没有运行代码测试。文档结构、代码块配对和 Mermaid 图数量已做静态检查；Mermaid 的最终视觉效果需在支持 Mermaid 的 Markdown 查看器中确认。

