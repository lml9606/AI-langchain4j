# 第二轮 Holdout 测评集设计

## 目标

第二轮 holdout 只用于验证通用检索改进，不参与修复方案调参。第一轮
`golden-holdout.jsonl` 和对应结果目录保持冻结。

## 数据集

- 文件：`src/test/resources/eval/golden-holdout-round2.jsonl`
- 样本数：20
- 分类数：10
- 分类：java-basic、jvm、java-concurrent、spring、mysql、redis、ai-app、distributed、network、linux
- 召回窗口：全部为 `topK=5`
- 每条期望关键词：3 个

## 出题约束

- query 不与 `golden-retrieval.jsonl`、`golden-holdout.jsonl` 重复。
- 不使用第一轮失败题 G1 的改写或同义变体。
- expectedKeywords 必须能在原始章节文档中直接找到，不从临时补充文档取数。
- 不修改检索阈值、不修改知识库内容，不针对单题增加答案。

## 知识来源核验

| 分类 | 原始文档 | 题目数 |
|---|---|---:|
| java-basic / jvm | `personal/interview/面试题融合版-分章节/01-Java基础.md` | 4 |
| java-concurrent | `personal/interview/面试题融合版-分章节/02-并发.md` | 3 |
| spring | `personal/interview/面试题融合版-分章节/03-Spring.md` | 3 |
| mysql | `personal/interview/面试题融合版-分章节/04-MySQL.md` | 2 |
| redis | `personal/interview/面试题融合版-分章节/05-Redis.md` | 2 |
| ai-app | `personal/interview/面试题融合版-分章节/06-AI应用开发.md` | 2 |
| distributed | `personal/interview/面试题融合版-分章节/07-分布式与中间件.md` | 2 |
| network | `personal/interview/面试题融合版-分章节/08-计算机网络.md` | 1 |
| linux | `personal/interview/面试题融合版-分章节/09-Linux排查.md` | 1 |

出题后已用脚本逐条检查 expectedKeywords 是否出现在对应原始文档中；任何缺失项都应先在
原章节文档补充并重新发布知识版本，不能在测评集里放宽关键词掩盖知识缺口。
