# 变更提案：ingestion-hardening

## Why
ingestion 归档后发现四处会真实伤人的缺口：上传上限只写在测试配置里、去重键不含可见性、worker 崩溃后 processing 卡片无人回收、失败文件没有清理。

## What Changes
- 上传体积上限：**生产 2MB**（`ragkb.upload.max-bytes=2097152`），仍流式落盘；测试用小值只为构造超限。
- 去重键：`content_hash + visibility`；同内容不同可见性各存一份。
- 崩溃恢复：启动/轮询时把超时 `processing` 重置；单篇最多 3 次，超限进 `failed`（死信）。
- 孤儿文件清理：每日扫描存储目录，清理库中无记录且超过保留时长的文件。

## 规格影响
- `openspec/specs/ingestion`：新增"上传体积上限""去重键""崩溃恢复""孤儿文件清理"四条需求（delta 见 specs/ingestion/spec.md）。

## 不做什么
- 不改切块规则与状态机名称；
- 不做多实例 `SKIP LOCKED` 抢占（单实例部署，README 已注明）。
