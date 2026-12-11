# 任务清单：citation-guard

- [x] Python 规则实现与 20 题回归（`spikes/citation-guard/`）
- [x] "强制重答仍越界"的拒答分支测试（`test_refusal_branch.py`）
- [ ] Java 组件 `CitationGuard`（抽取/校验/重答/拒答）
- [ ] 白名单来源改为检索结果的 chunk id 集合（与权限过滤后的结果一致）
- [ ] 指标埋点接入审计（拦截/重答/拒答/额外延迟）
- [ ] 20 题回归脚本改为调用 Java 组件（或在 Java 内复跑）
- [ ] 对外话术更新：只声明"引用可核对"，不声明"答案已验证"
