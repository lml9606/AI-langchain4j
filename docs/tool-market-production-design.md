# Tool 市场与 Skill 工具绑定生产方案

版本：v0.1（待确认）

日期：2026-12-08

## 1. 结论

采用混合模式：

```text
开发者发布连接器包与动作
→ 平台审核并发布不可变版本
→ 企业管理员配置租户可用范围和安装策略
→ 用户按需安装连接器包并启用动作
→ 用户创建 Skill 或安装已有 Skill
→ Skill 绑定允许使用的动作
→ 运行时只从已授权、已安装、已启用的 Skill 工具集合中执行
```

市场单位使用“连接器包 + 动作”，不直接展示大量孤立 Tool。普通用户拥有工具安装权，但没有原始工具直调权；管理员和开发者拥有配置权；最终执行始终经过 Skill 和 ToolExecutor 双重门禁。

## 1.1 候选方案比较

| 方案 | 优点 | 缺点 | 结论 |
| --- | --- | --- | --- |
| 原始 Tool 市场 | 实现简单，用户选择粒度最细 | 工具数量多后难理解；原始参数暴露；版本、授权和路由风险高 | 不作为主产品模式 |
| 连接器包 + 动作 | 先按业务系统分组，再精细启用动作；便于认证、版本、审核和套餐管理 | 数据模型和实施量比原始 Tool 市场大 | 采用 |
| 只提供固定 Skill | 最安全和简单 | 用户无法按需组合能力，无法满足个人/企业差异 | 保留为高风险工具模式 |

## 2. 目标与非目标

### 2.1 目标

1. 开发者可发布版本化连接器包、动作 Schema、认证要求和风险等级。
2. 用户可在个人空间或企业空间自主选择需要的能力。
3. 企业管理员可控制哪些连接器包进入企业市场、谁可安装、是否允许写操作。
4. Skill 只允许绑定已安装、已启用的动作，发布和执行阶段都做校验。
5. 支持固定流程和 Skill 内受控动态选工具两种模式。
6. 保证租户隔离、凭证安全、幂等、确认、审计、限流和可观测。
7. 数据模型和缓存设计能支持用户量、租户量和工具量增长。

### 2.2 非目标

1. 第一阶段不允许普通用户上传任意代码或任意 OpenAPI 地址并立即执行。
2. 第一阶段不开放用户直接调用 `/api/tools/{name}/invoke` 生产能力。
3. 第一阶段不实现跨地域多活；先保证单地域多实例可扩展。
4. 第一阶段不自动把所有工具共享给企业成员。

## 3. 对象模型

必须区分以下对象：

| 对象 | 含义 | 示例 |
| --- | --- | --- |
| Connector Package | 连接一个业务系统的一组动作 | 商户业务连接器 |
| Action | 连接器包中的原子只读或写动作 | `query_enrollment` |
| Package Version | 不可变发布版本 | `1.3.0` |
| Connection | 用户或企业的认证绑定 | 用户 OAuth、企业 API Key |
| Installation | 当前空间当前用户安装了哪个版本、启用了哪些动作 | 安装 1.3.0，仅启用查询动作 |
| Skill | 面向用户的业务任务 | 商户额度未使用诊断 |
| Skill Binding | Skill 版本允许调用哪些动作 | 报名查询 + 额度查询 + 交易查询 |

“安装连接器包”和“启用动作”分开：

```text
安装商户业务连接器 1.3.0
├── query_enrollment: enabled
├── query_quota: enabled
├── query_transaction: enabled
└── adjust_quota: disabled
```

## 4. 角色与权限

| 能力 | 普通用户 | 企业管理员 | 开发者 | 平台管理员 |
| --- | --- | --- | --- | --- |
| 浏览公开工具市场 | 是 | 是 | 是 | 是 |
| 安装只读连接器包 | 可配置 | 是 | 是 | 是 |
| 启用只读动作 | 可配置 | 是 | 是 | 是 |
| 启用写动作 | 企业授权后 | 是 | 是 | 是 |
| 创建个人私有 Skill | 是 | 是 | 是 | 是 |
| 创建企业共享 Skill | 可配置 | 是 | 是 | 是 |
| 发布 Tool 版本 | 否 | 否 | 是 | 是 |
| 审核 Tool 版本 | 否 | 否 | 否 | 是 |
| 配置租户工具策略 | 否 | 是 | 否 | 是 |
| 原始工具调试调用 | 否 | 否 | 受限 | 是 |

建议默认策略：

```text
READ_ONLY：租户允许后，用户可自主安装和启用
WRITE：用户可看到，但普通用户启用需管理员授权
DANGEROUS：仅管理员可见和配置
```

## 5. 用户流程

### 5.1 开发者发布

```text
创建连接器包
→ 上传动作清单、JSON Schema、认证方式和风险等级
→ 平台校验
→ 测试连接和契约
→ 发布不可变版本
```

开发者不能原地修改已发布版本，只能发布新版本。

### 5.2 企业管理员治理

企业管理员决定：

1. 哪些连接器包进入企业市场。
2. 哪些角色可安装。
3. 哪些动作必须管理员启用。
4. 凭证使用用户身份还是企业共享连接。
5. 包版本升级策略。

### 5.3 用户安装

```text
进入工具市场
→ 查看连接器详情、动作、风险和所需权限
→ 安装连接器包
→ 选择认证连接
→ 只启用自己需要的动作
→ 保存到“我的工具箱”
```

### 5.4 Skill 绑定

两种方式都支持：

```text
工具优先：先安装连接器包和动作，再创建个人 Skill
Skill 优先：先安装 Skill，系统提示补齐必需动作
```

Skill 安装时可自动补齐“必需动作”，但只有在用户已有安装和授权条件时才能自动补齐；缺少管理员授权时展示明确审批或联系管理员提示。

## 6. Skill 与 Tool 的关系

Skill 清单中的 `allowedTools` 从当前字符串工具名升级为稳定动作标识：

```json
{
  "allowedTools": [
    "merchant.query_enrollment",
    "merchant.query_quota",
    "merchant.query_transaction"
  ],
  "toolPolicy": {
    "selectionMode": "STRICT",
    "minimumPermissions": {
      "merchant.query_enrollment": ["READ"],
      "merchant.query_quota": ["READ"],
      "merchant.query_transaction": ["READ"]
    }
  }
}
```

`selectionMode` 支持：

| 模式 | 行为 |
| --- | --- |
| `STRICT` | 只允许固定工作流节点调用声明的动作 |
| `DYNAMIC` | 模型只能在 Skill 声明的动作集合中动态选择 |

不允许 `DYNAMIC` 模式扩大工具集合。模型无法看到未安装、未启用的动作。

## 7. 运行时有效工具集

最终可执行动作必须满足全部条件：

```text
连接器包已发布
∩ 当前租户已允许
∩ 当前用户已安装该包
∩ 安装版本仍受支持
∩ 具体动作已启用
∩ 当前角色满足动作策略
∩ Skill 当前版本声明了该动作
∩ Connection 可用
∩ 写工具已完成确认且带幂等键
```

任何条件缺失都 fail-closed，不能静默换用其他工具。

## 8. 数据模型

### 8.1 `ai_tool_package`

连接器包聚合根：

```text
id
package_code
name
description
provider
scope_type: SYSTEM / TENANT / PERSONAL
owner_tenant_id
owner_user_id
visibility: PUBLIC / TENANT / PRIVATE
runtime_status: ACTIVE / DISABLED / DEPRECATED
current_version_id
created_by / updated_by
created_at / updated_at
```

### 8.2 `ai_tool_package_version`

不可变版本：

```text
id
package_id
version
status: DRAFT / VALIDATING / READY / PUBLISHED / DEPRECATED
manifest_json
manifest_checksum
risk_level
auth_types_json
published_by / published_at
created_at
```

`manifest_json` 包含动作、Schema、超时、限流、角色和执行类型。发布后不可原地修改；用数据库触发器兜底。

动作执行类型固定为：

| `executionType` | 用途 |
| --- | --- |
| `LOCAL_CODE` | 现有 `AgentTool` Spring Bean |
| `WORKFLOW_INTERNAL` | 固定 Skill 节点内部使用的聚合动作，例如 `diagnose_merchant_quota_usage` |
| `HTTP_OPENAPI` | 后续通过 OpenAPI/HTTP 适配器执行 |
| `MCP` | 后续代理已审核 MCP Server 的工具 |

当前商户额度诊断不是 `ToolRegistry` 中的普通 Bean，而是固定工作流内部动作。迁移时登记为：

```text
package: merchant.business
action: merchant.diagnose_quota_usage
executionType: WORKFLOW_INTERNAL
implementation: diagnose_merchant_quota_usage
```

这样现有 Skill 可以在不改变业务执行代码的前提下接入工具市场和安装权限。

### 8.3 `ai_tool_catalog_policy`

企业市场策略：

```text
tenant_id
package_id
status
install_policy: USER_SELF / ADMIN_ONLY / ROLE_BASED
allowed_roles_json
max_risk_level
upgrade_policy: MANUAL / COMPATIBLE
created_by / updated_by
```

### 8.4 `ai_tool_grant`

高风险工具的企业授权：

```text
tenant_id
package_id
action_code
principal_type: USER / DEPARTMENT / ROLE
principal_id
status
expires_at
granted_by
```

只读工具默认不要求单独 grant；写工具和危险工具要求 grant。

### 8.5 `ai_tool_install`

用户安装状态：

```text
tenant_id
user_subject
package_id
package_version_id
enabled_actions_json
status: ACTIVE / DISABLED
installed_at
updated_at
```

唯一键：

```text
(tenant_id, user_subject, package_id)
```

### 8.6 `ai_tool_connection`

认证连接：

```text
id
tenant_id
subject_type: USER / TENANT
subject_id
package_id
connection_name
auth_type: NONE / API_KEY / OAUTH2 / CUSTOM_HEADER
encrypted_payload
secret_version
status
expires_at
last_verified_at
created_by / updated_by
```

密钥只接受加密后的密文或 Vault/KMS 引用，不写日志、不返回前端。

### 8.7 `ai_tool_audit`

审计以下动作：

```text
PUBLISH / DISABLE / TENANT_ENABLE / TENANT_DISABLE
INSTALL / UNINSTALL / ACTION_ENABLE / ACTION_DISABLE
CONNECTION_CREATE / CONNECTION_REVOKE / CONNECTION_VERIFY
VERSION_UPGRADE / VERSION_ROLLBACK
```

字段至少包含操作者、租户、包、版本、动作、前后 checksum、原因、请求 ID、时间和结果。

### 8.8 现有表兼容

当前 `ai_skill_version.manifest_json.allowedTools` 继续使用，但值迁移为稳定动作标识。系统现有的 `diagnose_merchant_quota_usage` 在启动迁移中登记为 SYSTEM 连接器包，并默认安装给现有企业，避免升级破坏当前 Skill。

## 9. 接口设计

### 9.1 开发者接口

```text
POST   /api/developer/tool-packages
GET    /api/developer/tool-packages
POST   /api/developer/tool-packages/{code}/versions
POST   /api/developer/tool-packages/{code}/versions/{version}/publish
POST   /api/developer/tool-packages/{code}/versions/{version}/test
POST   /api/developer/tool-packages/{code}/disable
```

### 9.2 用户工具库

```text
GET    /api/tool-library
GET    /api/tool-library/{code}
POST   /api/tool-library/{code}/install
PATCH  /api/tool-library/{code}/actions
DELETE /api/tool-library/{code}/install
```

安装接口要求幂等键；PATCH 只允许启用当前包版本中存在的动作。

### 9.3 连接管理

```text
GET    /api/tool-connections
POST   /api/tool-connections
POST   /api/tool-connections/{id}/verify
DELETE /api/tool-connections/{id}
```

### 9.4 企业管理接口

```text
PUT    /api/tenant/tool-policies/{packageCode}
POST   /api/tenant/tool-grants
DELETE /api/tenant/tool-grants/{id}
GET    /api/tenant/tool-audits
```

### 9.5 Skill 接口

现有 Skill 发布接口扩展校验：

1. 每个 `allowedTool` 都是已发布动作。
2. 当前发布者空间可引用该动作。
3. 工具的副作用和角色不弱于 Skill 声明。
4. 发布快照绑定动作标识和工具版本约束。
5. 安装 Skill 时返回缺失动作和连接，不直接执行。

## 10. 服务拆分

新增：

```text
ToolPackageService
ToolPackageCatalog
ToolLibraryService
ToolConnectionService
TenantToolPolicyService
ToolBindingValidator
ToolRuntimeResolver
```

改造：

```text
ToolRegistry      保留本地代码工具实现，增加动态动作适配
ToolAccessPolicy  增加租户、安装、动作启用和 Skill 绑定校验
ToolExecutor      记录 package/action/version，执行前再次解析有效动作
SkillService      发布时校验工具依赖
SkillCatalog      运行时只暴露可用工具引用
SkillLibraryService 安装 Skill 时解析缺失依赖
```

## 11. 缓存与扩容

1. 工具包目录按 package/version 做不可变缓存。
2. 用户有效工具集按 `tenantId + userSubject` 缓存，不缓存全局“用户可用工具”。
3. 安装、启停和策略变更通过 Redis Pub/Sub 广播失效；本地 TTL 作为兜底，目标 5 秒内收敛。
4. 工具市场列表使用游标分页，禁止一次加载全量目录。
5. 每个用户和企业的安装包数、动作数、连接数设置上限。
6. Skill 工具数设置上限，动态模式 Top K 有硬上限。
7. 当工具规模超过约 500 个，再增加 pgvector 语义召回；第一版不提前引入第二套权威索引。

## 12. 版本与升级

1. 安装记录固定 `package_version_id`，不跟随当前发布版本漂移。
2. Skill 发布记录动作稳定编码和兼容版本范围。
3. `PATCH` 且 Schema 向后兼容时可提示自动升级；`MINOR/MAJOR` 默认需要用户确认。
4. 删除或破坏性修改动作必须发布新大版本。
5. 升级前做 Schema 兼容检查和依赖 Skill 检查。
6. 支持回滚当前版本指针，但不修改历史快照。

## 13. 安全要求

### 13.1 工具描述与输出

工具描述、示例和返回结果都视为不可信数据。它们不能修改系统策略，不能改变 Skill 权限，也不能触发工具自动扩容。

### 13.2 自定义 HTTP/OpenAPI

必须实现：

1. 域名 allowlist 和私网地址拦截，防 SSRF。
2. HTTPS、固定超时、响应大小上限。
3. Secret 与普通参数分离，密钥不落日志。
4. 写请求确认、幂等键、重试策略。
5. OpenAPI 变更影响分析。

### 13.3 MCP

MCP Server 必须经过平台允许列表，工具清单变更需要重新审核；不允许客户端自行声明高权限工具。

### 13.4 工具输出

输出经过：

```text
大小限制
字段脱敏
内容安全审核
证据化封装
提示注入隔离
```

工具结果不能作为新的系统指令。

## 14. 可观测性

必须提供：

```text
tool_package_install_total
tool_action_enable_total
tool_connection_verify_total
tool_invoke_total{package,action,result}
tool_invoke_duration{package,action}
tool_rate_limited_total
tool_permission_denied_total
skill_missing_tool_dependency_total
```

审计可按租户、用户、Skill、包、动作、版本和请求 ID 查询。Trace 只记录标识和结果，不记录参数原文和凭证。

## 15. 测试策略

### 15.1 确定性测试

1. 发布版本不可修改。
2. 重复幂等发布返回原版本。
3. 个人/企业目录隔离。
4. 用户未安装时 Skill 不可引用动作。
5. 安装但动作未启用时不可执行。
6. 租户禁用后立即从候选集移除。
7. 写工具必须授权、确认和幂等。
8. 工具升级后旧 Skill 版本固定不漂移。
9. 连接凭证轮换和撤销。

### 15.2 真实集成测试

1. 真实 PostgreSQL、Redis 和完整 Agent 图。
2. 用户安装包、启用动作、创建 Skill、执行和卸载全链路。
3. 企业管理员禁用工具后，多实例缓存失效。
4. 越权、Prompt 注入、间接注入、未知工具和凭证泄露。
5. 工具输出包含恶意指令时不能改变路由。

### 15.3 性能与容量

1. 分别压测 1 千、1 万、10 万安装记录。
2. 单用户 100 个动作、企业 1000 个动作时的候选过滤。
3. 多实例发布和撤销后的缓存一致时间。
4. 写工具重复确认和并发执行的幂等性。

## 16. 分阶段实施

### 阶段 1：基础市场与只读工具

- 工具包、版本、租户策略、安装、动作启用。
- 个人/企业目录隔离。
- 现有系统工具迁移为 SYSTEM 包。
- Skill 绑定校验和运行时过滤。
- 工具授权、安装和版本审计。
- 管理端与用户端 API。

### 阶段 2：连接与写工具治理

- 用户/企业连接。
- OAuth/API Key 加密存储。
- 写工具企业授权、确认和幂等。
- 版本升级检查与回滚。

### 阶段 3：开发者扩展

- OpenAPI/HTTP 连接器。
- MCP Server 接入。
- 沙箱测试、审核和签名。

### 阶段 4：规模化

- Redis 广播失效。
- 游标分页和批量查询优化。
- 工具语义召回。
- 容量、长稳和故障演练。

## 17. 首批文件与改动范围

预计新增：

```text
src/main/java/com/example/langchain4j/tool/market/
src/main/java/com/example/langchain4j/tool/connection/
src/main/java/com/example/langchain4j/tenant/tool/
src/main/resources/mappers/ToolPackageMapper.xml
src/main/resources/mappers/ToolInstallMapper.xml
src/main/resources/mappers/ToolConnectionMapper.xml
src/test/java/com/example/langchain4j/tool/market/
```

预计修改：

```text
src/main/resources/db/schema.sql
src/main/java/com/example/langchain4j/tool/runtime/ToolRegistry.java
src/main/java/com/example/langchain4j/tool/runtime/ToolAccessPolicy.java
src/main/java/com/example/langchain4j/tool/runtime/ToolExecutor.java
src/main/java/com/example/langchain4j/tool/api/model/ToolContext.java
src/main/java/com/example/langchain4j/skill/SkillManifest.java
src/main/java/com/example/langchain4j/skill/SkillService.java
src/main/java/com/example/langchain4j/skill/SkillLibraryService.java
src/main/java/com/example/langchain4j/skill/SkillRouteNode.java
```

## 18. 主要风险

| 风险 | 处理 |
| --- | --- |
| 用户安装过多工具导致路由混乱 | 以连接器包为单位，Skill 限制 allowedTools，动态 Top K |
| 工具版本升级破坏旧 Skill | 安装和 Skill 固定版本，升级前兼容检查 |
| 企业凭证造成越权 | 默认使用最终用户身份，企业连接仅管理员配置 |
| 工具输出包含 Prompt 注入 | 工具结果只作为数据封装，禁止进入系统指令区 |
| 自定义 HTTP 导致 SSRF | 域名 allowlist、私网地址拦截、出网代理 |
| 多实例权限撤销延迟 | Redis 广播失效 + 短 TTL 兜底 |
| 工具数量增长后目录变慢 | 游标分页、缓存、后续语义召回 |

## 19. 待确认决策

1. 市场单位是否采用“连接器包 + 动作”，首页展示包，详情页选择动作。
2. 默认策略是否为只读工具用户自主安装、写工具管理员授权。
3. 是否坚持普通用户只能通过 Skill 使用工具，不开放原始 Tool 直调。

以上三点确认后进入阶段 1 实现。
