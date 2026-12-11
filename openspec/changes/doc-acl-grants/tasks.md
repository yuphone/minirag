# 任务清单：doc-acl-grants

## 1. 授权 API
- [x] 1.1 `DocService` 增加 ACL 查询、批量授权/取消、文档存在性判断
- [x] 1.2 `DocController` 增加 `GET /documents/{docId}/acl`、`POST .../grant`、`POST .../revoke`；仅 admin，未知用户回显，授权/取消写审计
- [x] 1.3 资料列表审计 action 改为 `documents.list`，避免污染 WAU

## 2. 工作台 UI
- [x] 2.1 管理员区增加“查看授权 / 授权 / 取消授权”，展示当前 ACL
- [x] 2.2 上传表单增加“授权给”，上传成功后自动调用授权接口
- [x] 2.3 修复拒答/不可用时反馈按钮仍显示（`.row[hidden]`）

## 3. 批量入库
- [x] 3.1 新增 `eval/upload_corpus.py`：登录、multipart 上传、轮询 ready、批量授权、写 manifest
- [x] 3.2 用 2 份真实文档验证：上传、ready、授权后目标用户可见

## 4. 测试与收口
- [x] 4.1 测试：admin 授权/取消、非 admin 403、未知用户回显、文档 404、审计
- [x] 4.2 `mvn -B verify` 通过
- [x] 4.3 `openspec validate --all --strict` 通过
