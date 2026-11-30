# 最终独立 Holdout 设计

## 结论

`golden-holdout-round3.jsonl` 是本次改进后的最终独立验证集。它是在第二轮暴露
“期望词只在全文出现、不在对应答案章节出现”的问题后新建的；没有根据第三轮结果
修改题目、关键词、知识库或门禁。

## 数据集

- 文件：`src/test/resources/eval/golden-holdout-round3.jsonl`
- 样本数：20
- 分类数：11
- 每条期望关键词：3 个
- 召回窗口：全部为 `topK=5`
- 用户门禁：通过率 >= 95%，平均覆盖率 >= 95%，执行错误 = 0

## 题目与知识来源

| 题目 ID | 分类 | 原章节标题 |
| --- | --- | --- |
| `r3-string-plus-loop` | java-basic | `01-Java基础.md / ### 2. String、StringBuilder、StringBuffer` |
| `r3-hashmap-treeify` | java-collection | `01-Java基础.md / ### 1. HashMap 底层原理` |
| `r3-finally-skip` | java-exception | `01-Java基础.md / ### 5. Java 异常体系` |
| `r3-rejection-policy` | java-concurrent | `02-并发.md / ### 18. 线程池` |
| `r3-volatile-meaning` | java-concurrent | `02-并发.md / ### 20. volatile 与 CAS` |
| `r3-chm-size` | java-concurrent | `02-并发.md / ### 70. ConcurrentHashMap 与 JUC 并发容器` |
| `r3-circular-dependency` | spring | `03-Spring.md / ### 27. Bean 生命周期与循环依赖` |
| `r3-filter-interceptor-aop` | spring | `03-Spring.md / ### 30. 过滤器、拦截器、AOP 与 Spring MVC 流程` |
| `r3-mybatis-placeholder` | spring | `03-Spring.md / ### 69. MyBatis 的 #{} 与 ${} 及一二级缓存` |
| `r3-index-invalidation` | mysql | `04-MySQL.md / ### 34. 最左前缀原则与索引失效` |
| `r3-deep-page` | mysql | `04-MySQL.md / ### 38. 深分页与 COUNT 优化` |
| `r3-cache-consistency` | redis | `05-Redis.md / ### 40. Redis 持久化与缓存一致性` |
| `r3-redis-cluster` | redis | `05-Redis.md / ### 40. Redis 持久化与缓存一致性` |
| `r3-function-calling` | ai-app | `06-AI应用开发.md / ### 47. Function Calling 与 Agent` |
| `r3-hallucination-guard` | ai-app | `06-AI应用开发.md / ### 49. 幻觉问题与 Prompt 工程` |
| `r3-llm-call-guard` | ai-app | `06-AI应用开发.md / ### 50. LLM 调用的工程化保障` |
| `r3-distributed-transaction` | distributed | `07-分布式与中间件.md / ### 57. 分布式事务` |
| `r3-snowflake` | distributed | `07-分布式与中间件.md / ### 60. 分布式 ID` |
| `r3-http2` | network | `08-计算机网络.md / ### 63. HTTP 版本演进` |
| `r3-heap-troubleshooting` | linux | `09-Linux排查.md / ### 64. Linux 常用排查命令` |

## 核验方法

每个 expectedKeyword 都按上表定位到指定 `###` 标题，只扫描该标题到下一个 `###`
之间的答案正文；20 题、60 个关键词的缺失数为 0。这样避免“关键词确实在整篇文档里，
但不在该题对应答案里”的假评测。

结构测试 `HoldoutRound3SetTest` 还会校验：

- 正好 20 条；
- ID 和 query 唯一；
- 至少 6 个分类；
- 每题 2~4 个关键词；
- 不与 25 题回归集、第一轮和第二次预备 holdout 重题。

## 结果边界

第二轮 `golden-holdout-round2.jsonl` 在观测后保留为开发诊断集，其 90% 结果不改成
100% 再冒充独立验证。第一轮 `golden-holdout.jsonl` 和结果目录同样保持冻结。
