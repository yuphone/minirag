# eval Specification

## Purpose

定义北极星数据平台问答能力的可复跑评测口径：固定题集与 gold 文档、recall/拒答/correction 指标、检索/重排/生成三段耗时，以及报告与阈值规则；用于回归与上线前证据，不把合成语料结果当作真实业务结论。

## Requirements

### Requirement: 评测集构成
评测集 SHALL 包含 20–30 道题的基线集，并 SHALL 标注题型：单句可答、跨段可答、无答案；首轮 SHALL 使用合成语料并把题目明确标为"合成"，B9 开放前 SHALL 替换为真实语料题。

#### Scenario: 合成题标注
- **WHEN** 报告引用首轮评测结果
- **THEN** 报告中明确写明"合成语料"，不得当作真实数据

#### Scenario: 无答案题
- **WHEN** 评测题在语料中没有答案
- **THEN** 题目标注为 `no_answer`，期望行为是拒答而非编造

### Requirement: 评测指标
评测 SHALL 计算 recall@20、recall@3、MRR@3、拒答准确率、`citation_check` 分布与 correction 率，并 SHALL 按题型分别报告。

#### Scenario: 指标口径
- **WHEN** 生成评测报告
- **THEN** 每项指标给出分母、分子与百分比，correction 率以"重答次数 / 全部回答数"计算

### Requirement: 三段耗时
评测 SHALL 分别统计检索、重排、LLM 首字三段耗时，并给出 P50 与 P95；用户侧 TTFT SHALL 定义为 `retrievalMs + rerankMs + firstTokenMs`，LLM 首字单独报告但 SHALL NOT 单独与 3 秒阈值比较。

#### Scenario: 首字延迟
- **WHEN** 汇总一次评测运行
- **THEN** 报告中 `retrievalMs`、`rerankMs`、`firstTokenMs` 各有一组 P50/P95，并另给出 user TTFT 与 LLM TTFT 两组 P50/P95

#### Scenario: 阈值比较
- **WHEN** 判断 TTFT 是否达标
- **THEN** 只比较 user TTFT P95 与 3 秒，不拿 LLM 段单独比较

### Requirement: 阈值与报告
评测 SHALL 输出到 `docs/eval/YYYY-MM-DD.md`；recall@3 SHALL ≥ 0.7，单用户 TTFT P95 SHALL ≤ 3 秒；correction 率超过 5% SHALL 标记为"需复核"。未达阈值 SHALL 在报告中显式标红。

#### Scenario: 阈值未达
- **WHEN** recall@3 低于 0.7
- **THEN** 报告结论标为不通过，并列出未命中的题目

#### Scenario: 修正率超限
- **WHEN** correction 率大于 5%
- **THEN** 报告标记"需复核"，不得直接宣称达标

### Requirement: 执行方式
评测 SHALL 通过生产 HTTP API 执行（登录、上传、提问、SSE），SHALL NOT 直接调用 spike 脚本或内部服务；CI SHALL 只跑 3–5 题冒烟，全量评测手动执行。

#### Scenario: CI 冒烟
- **WHEN** CI 运行评测冒烟
- **THEN** 只执行 3–5 题，失败即阻断合并
