# 个人空间、企业空间与技能库测试说明

## 1. 当前规则

```text
每个用户自动拥有一个个人空间
每个用户第一阶段最多加入一个企业空间
用户通过空间切换接口获取新的空间 Token
个人空间和企业空间的会话、记忆、知识数据相互隔离
企业 Skill 必须授权给用户、部门或角色
用户安装 Skill 后才会参与自动路由
```

## 2. 数据隔离方式

```text
个人空间主体：username
企业空间主体：b:tenantCode:username
```

业务表继续使用现有 `user_id` 隔离；企业空间通过作用域主体自然隔离，
不需要给所有业务表同时增加一套新的用户主键。

## 3. 创建企业

平台管理员首先需要在个人空间登录，并具备全局 `ADMIN` 角色。

```http
POST /api/tenants
Authorization: Bearer <PLATFORM_ADMIN_PERSONAL_TOKEN>
Content-Type: application/json

{
  "tenantCode": "acme",
  "name": "Acme 企业"
}
```

创建后，创建者自动成为该企业管理员。

## 4. 切换企业空间

```http
POST /api/spaces/switch
Authorization: Bearer <PERSONAL_TOKEN>
Content-Type: application/json

{
  "tenantCode": "acme"
}
```

响应会返回新的 Token、`tenantId` 和 `spaceType=BUSINESS`。
之后所有企业操作使用这个新 Token。

查询可切换空间：

```http
GET /api/spaces
Authorization: Bearer <ANY_ACTIVE_SPACE_TOKEN>
```

## 5. 创建部门和成员

```http
POST /api/tenants/departments
Authorization: Bearer <BUSINESS_ADMIN_TOKEN>

{
  "deptCode": "SUPPORT",
  "name": "客服部"
}
```

添加成员：

```http
POST /api/tenants/members
Authorization: Bearer <BUSINESS_ADMIN_TOKEN>

{
  "username": "support1",
  "departmentId": 1,
  "role": "SUPPORT"
}
```

## 6. 给 Skill 授权

```http
POST /api/skills/merchant_quota_usage_diagnosis/grants
Authorization: Bearer <BUSINESS_ADMIN_TOKEN>

{
  "principalType": "DEPARTMENT",
  "principalId": "1",
  "enabled": true
}
```

`principalType` 支持：

```text
USER
DEPARTMENT
ROLE
```

## 7. 从技能库安装

客服切换企业空间后：

```http
GET /api/skill-library
Authorization: Bearer <SUPPORT_BUSINESS_TOKEN>
```

未授权时列表为空；获得部门授权后可以看到 Skill：

```json
[
  {
    "skillCode": "merchant_quota_usage_diagnosis",
    "name": "商户额度未使用诊断",
    "version": 1,
    "scopeType": "SYSTEM",
    "installed": false
  }
]
```

安装：

```http
POST /api/skill-library/merchant_quota_usage_diagnosis/install
Authorization: Bearer <SUPPORT_BUSINESS_TOKEN>
```

卸载：

```http
DELETE /api/skill-library/merchant_quota_usage_diagnosis/install
Authorization: Bearer <SUPPORT_BUSINESS_TOKEN>
```

## 8. 对话中的路由

自动选择：

```json
{
  "query": "帮我查一下 M001 这个月为什么没使用额度"
}
```

手动指定已安装 Skill：

```json
{
  "query": "查询 M001 本月额度使用情况",
  "requestedSkillCode": "merchant_quota_usage_diagnosis"
}
```

手动指定也必须是当前空间已授权且已安装的 Skill。

## 9. 预期验证

1. 个人空间技能库不显示企业商户诊断 Skill。
2. 企业成员未获授权时技能库为空。
3. 授权到部门后，部门成员可以看到 Skill。
4. 未安装时自动路由不会选择该 Skill。
5. 安装后自动路由可以选择该 Skill。
6. 切换回个人空间后，企业会话和 Skill 候选不可见。
7. 用户只能查询已授权商户。
8. 卸载 Skill 后它不再参与自动路由，但历史数据保留。
