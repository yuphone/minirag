# eval-harness 收口计划（冻结）
HEAD: ea72294
变更: eval-harness（未归档）
冻结: 不再改行为；仅允许为完成五项所必需的修复，单独提交并说明原因。

## 五项
1) FakeChatModel + half-open 测试：正常/慢/失败三模式；open→30s 试探→恢复/再 open。
2) holdout 30–50 题，≥10–15 no_answer；独立改写；只验证不调参；报告分布/AUC/重叠。
3) 0.10 三次运行：时间戳、availability、正常/降级 TTFT、5/5 拒答、0 误拒、中位数；unavailable 单列。
4) CI 3–5 题 HTTP 冒烟：随机端口、登录+CSRF+SSE、假模型、无百炼 key、失败阻断。
5) 勾 4.3/7.1/7.4/7.5/7.7 → openspec validate --all --strict → mvn -B verify → 归档 eval-harness。

## 验收
- 5/5 必须来自 0.10 新报告，不得用 0.177 旧数据；
- 0.10 掉 5/5：修 [[NO_ANSWER]]/后置校验，不回调 0.177；
- holdout AUC 接近 0.5：阈值只做极低分早退，主防线转哨兵+后置；
- 任何一项不过，不归档。

## 边界
B9 关闭；2C2G/20/5000 未验证；ops-db-roles 未实施；customer-portal 等。
