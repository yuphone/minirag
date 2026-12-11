# 变更提案：doc-acl-grants

## Why
上传只在 `doc_acl` 里给上传者写一行，其他内部用户默认看不到这份资料；试点要批量入库 50–100 份并让 10–20 名用户共用，目前没有授权 API/UI，只能手工 SQL，容易漏授、也没有审计。批量入库脚本也无法在入库后自动授权。

## What Changes
- 新增仅管理员可用的资料授权 API：
  - `GET /api/v1/documents/{docId}/acl` 查看当前授权；
  - `POST /api/v1/documents/{docId}/acl/grant` 按用户名批量授权；
  - `POST /api/v1/documents/{docId}/acl/revoke` 按用户名批量取消授权；
  - 未知用户名回显，不静默失败；授权/取消都写审计。
- 工作台管理员区增加“查看授权 / 授权 / 取消授权”；上传表单增加“授权给”，上传成功后自动授权。
- 新增批量入库脚本 `eval/upload_corpus.py`：上传 → 轮询 `ready` → 授权 → 写本地 `manifest.csv`。
- 修复拒答/不可用时反馈按钮仍显示的问题（`.row { display:flex }` 覆盖 `[hidden]`）。
- 资料列表审计 action 从 `query` 改为 `documents.list`，避免把“看一眼列表”算成提问，污染试点 WAU。

## 规格影响
- `openspec/specs/auth/spec.md` 新增“资料授权管理”要求（ADDED）；现有可见性规则不变：内部角色按 ACL 可见全部，客户还需 `external + published`。

## 不做什么
- 不做按部门/角色的批量授权（先按用户名）；不做客户门户；不改检索过滤与发布规则。
- 不改变上传体积/格式限制（仍为 UTF-8 `.txt/.md`、≤2MB）。

## 验收
1. 管理员授权后，目标内部用户立即可见；客户仍只看到 `external + published` 的资料。
2. 非管理员调用授权接口返回 403 并留审计；文档不存在返回 404；未知用户名回显在 `unknown` 中。
3. 批量脚本可对指定目录上传并授权，`manifest.csv` 记录文件名、docId、状态与授权结果；重复上传复用已有 docId。
4. `mvn -B verify` 与 `openspec validate --all --strict` 通过。
