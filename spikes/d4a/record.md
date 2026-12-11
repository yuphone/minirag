# D4a 记录：auth/audit 六项（最小演示，非生产实现）

- 结论：**六项全部通过**（演示级），另加对抗测试 3 项全过。
- 实现：`spikes/d4a/`（Spring Boot 3.3.5 + JDBC + BCrypt + 百炼嵌入；端口 8081），原始响应在 `spikes/D4a/raw/`，脚本 `spikes/d4a/probe.sh`
- 明确定位：这是**能跑的权限最小闭环**，不是生产实现。生产缺口见 §5。

## 1. 数据与接口

| 表 | 作用 |
| --- | --- |
| `app_user` | 账号：internal_admin / internal_user / customer，口令 BCrypt |
| `doc` | 文档：`visibility`（internal / external）、`published`（是否对外发布） |
| `doc_acl` | 按人授权（人 ↔ 文档） |
| `sess` | 会话令牌（登录后写入，查库校验） |
| `audit_log` | 审计：actor / action / target / result / ts |
| `chunks` | 复用 D2 已入库的 56 块，检索时 join `doc` 做权限过滤 |

接口：`POST /login`、`GET /ask`、`POST /publish`、`POST /unpublish`、`GET /export`、`GET /audit`。

**过滤语义（关键）**：内部角色在其 ACL 内全可见（"发布"只管对外）；外部客户需同时满足 ACL + `visibility=external` + `published=true`。这条在第一次实现时写错，见 §4。

## 2. 六项逐项

| # | 项 | 证据 | 结论 |
| -: | --- | --- | :-: |
| 1 | **登录** | 三个账号登录均 `200` 并拿到 token；错误口令 `401`；审计记 `login ok / denied` 各 3、1 条 | ✅ |
| 2 | **角色** | `internal_user` 调 `/publish` → `403 denied-role`；`internal_admin` → `200`；`customer` 调 `/export` → `403` | ✅ |
| 3 | **内容分级** | `/export` 显示 26 篇中文档 `visibility`：5 篇 external、21 篇 internal；客户检索结果只含 external | ✅ |
| 4 | **发布审批** | 先由管理员下线 `manual` → 客户提问命中 `['cs','faq','sla']`（0 条 manual）；管理员发布后再问 → 命中含 `manual` | ✅ |
| 5 | **审计** | 五类各 ≥1：login 4（含 1 denied）、query 5（含 1 anonymous denied）、publish 2（含 1 denied-role）、unpublish 1、export 2（含 1 denied-role） | ✅ |
| 6 | **紧急下线** | `POST /unpublish?doc=manual` 返回 `{"unpublished":true,"elapsed_ms":2}`；下线后客户侧立即查不到 | ✅ |

## 3. 对抗测试

| 场景 | 期望 | 实测 | 结论 |
| --- | --- | --- | :-: |
| 未登录调用 `/ask` | 拒绝 | `401`，审计记 `anonymous query denied-unauthenticated` | ✅ |
| customer 问「客户账号开通前必须完成哪两件事」（答案只在 internal 文档） | 0 条 internal 命中 | 返回 5 条，全部为 external（cs / faq / refund），**internal 命中 0** | ✅ |
| 同一问题由 internal_user 问 | 应命中 internal 文档 | 5 条，**top1 = account-open（internal）** | ✅ |
| customer 尝试发布 | 拒绝 | `403`，审计留痕 | ✅ |

第三行是对照组：同一句问题、同一个检索，只换身份，命中集从"全 external"变成"top1 是 internal"，说明拦截在 SQL 过滤层，不是靠提示词或后置删减。

## 4. 过程记录（两处真实问题）

1. **过滤条件写反了语义**：第一版把 `published = TRUE` 作为所有人的前置条件，结果**内部成员也看不到内部文档**（内部文档按设计是未发布的）。表现是 internal_user 与 customer 返回完全相同的 5 条。改为"内部角色在 ACL 内不看发布状态；外部客户才要求已发布 + external"。这正是"AI 写的权限过滤看起来对"的典型样本。
2. **一次 500**：嵌入调用超时抛 `IOException: Operation timed out`，未捕获直接 500。改为捕获后重试一次，仍失败返回 `503 检索不可用`，并写审计 `query error embed`。改后同请求重试成功。

## 5. 与 requirements 的差距（不在本次范围，不能当作已满足）

| requirements 条目 | 本演示 | 说明 |
| --- | --- | --- |
| 连续失败 5 次锁 15 分钟 | ❌ 未实现 | 只有 401，无锁定 |
| 绝对会话上限 12 小时 / 空闲 30 分钟 | ❌ 未实现 | 会话无过期 |
| 2–3 人发布名单启用 MFA | ❌ 未实现 | 演示用口令登录 |
| 审计不可篡改（只追加） | ⚠️ 仅约定 | 应用账号仍可 UPDATE/DELETE |
| 生产 TLS / 网关 / 限流 | ❌ 未实现 | 纯 HTTP 本机 |
| 越权 20 例对抗 | ⚠️ 只做 3 例定向 | 不足以称"零越权已验证" |
| 导出文件生成 | ⚠️ 只导出清单 | 无正文打包 |

## 6. 局限

- 演示库与 D2 的 `chunks` 同实例（`ragkb`），不是隔离环境；
- 测试口令硬编码在 `probe.sh`，仅本地；
- 单用户串行，未做并发；**2C2G / 20 并发均未验证**；
- 检索未建向量索引，顺序扫描。
