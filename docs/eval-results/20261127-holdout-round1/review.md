# Holdout 第一轮独立验收

## 结论

有条件通过：门禁通过，但未达到 95% 目标。

## 证据核对

- 测评集：`src/test/resources/eval/golden-holdout.jsonl`
- 样本数：15
- 分类数：7
- 与回归集 query 重复：0
- 执行错误：0
- 通过：14
- 失败：1
- 通过率：93.33%
- 平均覆盖率：97.78%
- P95：374ms
- 门禁阈值：通过率 80%，平均覆盖率 70%

原始证据：

- `raw.jsonl`
- `verdict.md`
- `summary.md`
- `meta.json`

## 唯一失败

`g1-region-pause`

- 查询：G1 收集器为什么适合大堆内存？
- 期望：Region、Mixed GC、停顿
- 实际命中：Mixed GC、停顿
- 缺失：Region
- 判定：真实检索漏召回，不是知识缺失。原始文档
  `personal/interview/面试题融合版-分章节/01-Java基础.md` 第 160~162 行已经包含
  Region、Mixed GC 和停顿的完整答案。

## 验收说明

- 本轮没有修改知识库、检索参数、测评题或验收阈值。
- 回归基线因 caseFile 不同已正确跳过，没有拿原 25 条基线误判 holdout。
- 该失败保留给下一轮通用检索优化使用；本轮不针对单题改知识或关键词。
