# openspec 目录说明

本目录按 OpenSpec 的约定手工维护（`specs/` 存基准规格，`changes/` 存变更提案与任务）。

## 为什么是手建的
环境里没有 OpenSpec CLI：`openspec` 命令不存在，npm 上同名包是 `0.0.0` 占位（无 bin），`npx openspec` 报 "could not determine executable to run"。因此**没有执行 `openspec init`，也没有跑过 `openspec validate`**。

若后续装上真正的 CLI：
1. 在仓库根执行 `openspec init --tools codebuddy --scope project`；
2. 用生成的骨架替换本目录的空壳文件（保留 `specs/*/spec.md` 与 `changes/*` 的内容）；
3. 跑 `openspec validate` 并修格式差异（主要是标题层级与 Scenario 写法）。

## 目录约定
- `project.md`：项目级约定（上游事实源、边界、生产序列）；
- `specs/<capability>/spec.md`：该能力的"必须做什么"，不写实现；
- `changes/<id>/{proposal,tasks,design}.md`：一次变更的范围、任务与实现取舍。
