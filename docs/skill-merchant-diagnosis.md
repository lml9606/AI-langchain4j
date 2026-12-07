# 商户额度未使用诊断 Skill 使用说明

## 1. 能力边界

本 Skill 面向客服和管理员，用自然语言查询指定商户某个月的报名、额度和交易使用情况。

示例：

```text
帮我查一下商户 M001 这个月报名了为什么没使用额度
```

系统会自动选择 `merchant_quota_usage_diagnosis`，执行固定只读链路：

```text
Skill 路由
→ 解析商户编号和月份
→ 校验客服商户授权
→ 查询报名
→ 查询额度
→ 查询交易
→ 生成确定性诊断结论
→ 任务回答
→ 写跨商户审计
```

本 Skill 不修改报名、额度或交易数据。

## 2. 角色与授权

| 角色 | 权限 |
| --- | --- |
| `USER` | 不能查询其他商户 |
| `SUPPORT` | 只能查询被明确授权的商户 |
| `ADMIN` | 可以查询全部有效商户 |

客服角色由运维 SQL 设置：

```sql
UPDATE ai_user SET role = 'SUPPORT' WHERE username = '<客服登录名>';
```

角色写入 JWT，变更后需重新登录。

商户诊断 Skill 属于企业空间能力。用户需要：

```text
登录个人空间
→ 切换到企业空间
→ 从技能库安装已授权 Skill
→ 才能参与自动路由
```

企业管理员可以把 Skill 授权给部门、角色或个人：

```http
POST /api/skills/merchant_quota_usage_diagnosis/grants
Authorization: Bearer <BUSINESS_ADMIN_TOKEN>
Content-Type: application/json

{
  "principalType": "DEPARTMENT",
  "principalId": "12",
  "enabled": true
}
```

## 3. 商户主数据

### 创建商户

```http
POST /api/merchants
Authorization: Bearer <ADMIN_TOKEN>
Content-Type: application/json

{
  "merchantNo": "M001",
  "merchantName": "示例商户",
  "ownerUserId": "merchant-user-001",
  "status": "ACTIVE"
}
```

`ownerUserId` 是报名、额度、交易数据所属的现有 `user_id`。

### 授权客服

```http
POST /api/merchants/M001/support-access
Authorization: Bearer <ADMIN_TOKEN>
Content-Type: application/json

{
  "supportUserId": "support-user-001",
  "enabled": true
}
```

撤销时把 `enabled` 改为 `false`。

## 4. Skill 管理

系统首次启动会幂等写入并发布：

```text
skillCode: merchant_quota_usage_diagnosis
version: 1
workflowType: MERCHANT_QUOTA_DIAGNOSIS
allowedRoles: SUPPORT / ADMIN
allowedTools: diagnose_merchant_quota_usage
```

### 查询 Skill

```http
GET /api/skills
Authorization: Bearer <ADMIN_TOKEN>
```

### 发布新版本

```http
POST /api/skills/merchant_quota_usage_diagnosis/versions
Authorization: Bearer <ADMIN_TOKEN>
Idempotency-Key: publish-20261206-001
Content-Type: application/json

{
  "workflowType": "MERCHANT_QUOTA_DIAGNOSIS",
  "routingDescription": "客服查询商户本月报名、额度和交易使用情况",
  "examples": [
    "查一下商户 M001 本月为什么没使用额度",
    "核对商户本月报名和额度"
  ],
  "allowedRoles": ["SUPPORT", "ADMIN"],
  "allowedTools": ["diagnose_merchant_quota_usage"],
  "systemInstruction": "先给结论，再列出报名、额度、交易证据。",
  "reason": "调整路由描述"
}
```

服务端会重新校验工作流、角色和工具；不符合白名单直接拒绝。
`Idempotency-Key` 可选；重复使用同一 key 会返回首次发布版本，不重复生成版本。

### 停用、恢复和回滚

```http
POST /api/skills/merchant_quota_usage_diagnosis/disable?reason=线上异常
POST /api/skills/merchant_quota_usage_diagnosis/enable?reason=故障恢复
POST /api/skills/merchant_quota_usage_diagnosis/rollback/1?reason=回退到稳定版本
```

停用后新请求不再选择该 Skill。回滚只切换当前版本指针，不修改历史快照。

## 5. 对话调用

客服登录后继续使用原接口：

```http
POST /api/agent/chat
Authorization: Bearer <SUPPORT_TOKEN>
Content-Type: application/json

{
  "query": "帮我查一下商户 M001 这个月报名了为什么没使用额度"
}
```

响应新增：

```json
{
  "skillCode": "merchant_quota_usage_diagnosis",
  "skillVersion": 1,
  "businessData": [],
  "citations": []
}
```

`businessData` 包含商户、报名、额度和交易行，`citations` 包含可追溯证据。

## 6. 诊断结论

| `outcomeCode` | 含义 |
| --- | --- |
| `NO_ENROLLMENT` | 该月没有报名记录 |
| `NO_QUOTA` | 有报名但没有关联额度 |
| `QUOTA_UNUSED` | 有报名和额度，但本月没有交易且已用额度为 0 |
| `LEDGER_MISMATCH` | 已用额度大于 0，但没有交易流水 |
| `QUOTA_USED` | 已查询到交易流水或额度已使用 |

## 7. 审计

每次跨商户诊断写入 `ai_merchant_diagnosis_audit`：

- 操作客服；
- 角色；
- 会话和请求 ID；
- Skill 编码和版本；
- 商户编号和月份；
- 成功/失败；
- 诊断结论；
- 错误码；
- 耗时。

成功查询的审计写入失败时，整个诊断 fail-closed，避免无审计的跨商户数据访问。
