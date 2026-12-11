# 项目约定（OpenSpec）

- 上游单一事实源：`docs/requirements.md`（v0.2.4）与 `docs/adr/0001-tencent-cloud-plus-bailian-api.md`（v2.1）。
- 规格（specs/）描述"系统必须做什么"，不写实现；实现选择写进 ADR 或 design。
- 每个变更（changes/）必须回答：为什么改、改哪些规格、怎么验收、回滚方式。
- 不得在规格里写具体框架/类名；不得把未验证的指标写成事实（2C2G、20 并发、5,000 份）。
- Spike 代码在 `spikes/`，不合并 `main`；生产代码在 `server/`。
