# openspec 目录说明

本目录由 **OpenSpec CLI 生成并校验**，不再手工维护空壳。

## 环境与命令

| 项 | 值 |
| --- | --- |
| CLI 包名 | `@fission-ai/openspec`（不是 `openspec` / `@openspec/cli` / `openspec-cli`） |
| 版本 | 2.3.0 |
| 初始化 | `openspec init --tools codebuddy --scope project` |
| 校验 | `openspec validate --all --strict` → **12 passed, 0 failed** |

> 之前的空壳目录（手工维护版）已备份到 `/tmp/openspec-manual-backup-20261211-142821`，`specs/` 与 `changes/` 内容已迁入本目录。

## 目录约定

- `config.yaml`：由 init 生成（`schema: spec-driven`），只在需要项目级规则时补充；
- `project.md`：项目级约定（上游事实源、边界、生产序列）；
- `specs/<capability>/spec.md`：基准规格，必须含 `## Purpose` 与 `## Requirements`，每条需求用 `### Requirement:` + `#### Scenario:`；
- `changes/<id>/`：一次变更，`proposal.md` / `tasks.md` / `design.md`（可选）；
- `changes/<id>/specs/<capability>/spec.md`：**delta**，用 `## ADDED Requirements` / `## MODIFIED Requirements` 等标题，每条需求至少一个 Scenario；
- `changes/archive/`：归档区，未使用的变更不要放进去。

## 当前规格与变更

规格 8 份：`auth`、`ingestion`、`retrieval`、`answering`、`citation-integrity`、`ops`、`web-console`、`customer-portal`。

变更 4 个：

| 变更 | 状态 | delta 落在 |
| --- | --- | --- |
| `bootstrap-ragkb` | 骨架已落地 | `ops`（存活探针） |
| `auth-foundation` | 待执行 | `auth`（登录、分级、发布下线） |
| `citation-guard` | Python 已验，Java 待移植 | `citation-integrity`（拒答分支与指标） |
| `auth-hardening` | 待执行 | `auth`（锁定、会话上限、MFA、审计只追加） |

## 易错点（已踩过）

1. 节标题必须是英文 `## Purpose` / `## Requirements`，写成「目的 / 需求」会直接校验失败；
2. `Purpose` 少于约 50 字符会触发 WARNING，`--strict` 下按失败处理；
3. change 必须有 delta（`specs/<capability>/spec.md` + `## ADDED Requirements`），否则报 "No deltas found"；纯工具类变更可在 `.openspec.yaml` 里写 `skip_specs: true`，但本项目选择"用 delta 说话"。
