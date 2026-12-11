# ingestion 规格

## Purpose

把资料安全地收进系统：提交即给回执，按 500 字 / 重叠 50 切块，保证任一结论都能回溯到原文位置，且内部入库在 10 分钟内可被检索。

## Requirements

### Requirement: 提交回执
系统 SHALL 在提交后立即返回"已收下"或"未收下 + 原因"。

#### Scenario: 格式不支持
- **WHEN** 提交不支持的格式
- **THEN** 返回未收下与具体原因，且不产生半成品记录

### Requirement: 切块
系统 SHALL 按 500 字、重叠 50 切块，块序号从 0 连续，且在状态为 `ready` 前不得对外可见；切块规则变更视为检索口径变更，须重跑评测。

#### Scenario: 长文档
- **WHEN** 入库一份 1,200 字的资料
- **THEN** 产生 3 块，块序号为 0、1、2

#### Scenario: 未完成前不可见
- **WHEN** 文档状态仍为 `processing`
- **THEN** 检索不返回其任何块

### Requirement: 入库时限
系统 SHALL 在单份 50 页以内资料提交后 10 分钟内使其可被检索，内部入库不设审批。

#### Scenario: 内部资料
- **WHEN** 内部成员提交资料
- **THEN** 10 分钟内可被检索到，无需审批

### Requirement: 上传回执
系统 SHALL 在接收文件后立即返回"已收下"或"未收下 + 原因"，SHALL NOT 在上传请求内等待嵌入完成。

#### Scenario: 正常上传
- **WHEN** 内部成员上传一份 txt
- **THEN** 返回 201 与 `docId`，状态为 `pending`

#### Scenario: 空文件
- **WHEN** 上传空文件
- **THEN** 返回 400，`reason` 说明内容为空，且不落盘

#### Scenario: 超出体积上限
- **WHEN** 上传超过上限的文件
- **THEN** 返回 413，且不落盘

### Requirement: 内容去重
系统 SHALL 以 SHA-256 内容哈希去重：同一内容重复上传时返回已有 `docId`，SHALL NOT 重复切块。

#### Scenario: 重复上传
- **WHEN** 同一份内容上传两次
- **THEN** 第二次返回相同 `docId`，chunks 数量不变

### Requirement: 异步处理与状态
系统 SHALL 以 `pending / processing / ready / failed` 表达处理状态；失败时 SHALL 记录原因，且 SHALL NOT 留下半篇块。

#### Scenario: 处理成功
- **WHEN** worker 处理完一篇资料
- **THEN** 状态为 `ready`，块数与切块规则一致

#### Scenario: 嵌入失败
- **WHEN** 嵌入连续失败超过重试次数
- **THEN** 状态为 `failed`，该文档 chunks 数为 0

### Requirement: 可检索时限
系统 SHALL 在提交后 10 分钟内使资料可被检索（由后台 worker 保证，不阻塞上传接口）。

#### Scenario: 队列推进
- **WHEN** 上传后 worker 运行
- **THEN** 状态从 `pending` 经 `processing` 到 `ready`

### Requirement: 删除级联
系统 SHALL 在删除资料时一并清理其块、授权与落盘文件，并记录审计。

#### Scenario: 删除后不可见
- **WHEN** 管理员删除一份资料
- **THEN** chunks 与 doc_acl 中该 docId 的行数为 0，文件被移除

### Requirement: 上传权限
系统 SHALL 仅允许内部角色（admin / internal）上传；客户上传返回 403，并记录审计。

#### Scenario: 客户上传
- **WHEN** 客户账号调用上传
- **THEN** 返回 403，且审计记 `upload denied-role`

### Requirement: 上传体积上限
系统 SHALL 将单文件上限设为 2MB，并以流式方式落盘；测试环境可使用更小上限以便构造超限场景。

#### Scenario: 生产上限
- **WHEN** 生产环境上传超过 2MB 的文件
- **THEN** 返回 413，且不落盘

### Requirement: 去重键
系统 SHALL 以 `content_hash + visibility` 去重：同一内容在不同可见性下 SHALL 各存一份，不得复用。

#### Scenario: 同内容不同可见性
- **WHEN** 先上传为内部、再上传同样内容为可对外
- **THEN** 生成两个不同 `docId`，两篇独立存在

### Requirement: 崩溃恢复
系统 SHALL 在 worker 启动或轮询时把超时仍处于 `processing` 的文档重置；单篇尝试次数 SHALL 有上限，超限置 `failed` 且不再自动重试。

#### Scenario: 超时重置
- **WHEN** 文档在 `processing` 停留超过阈值
- **THEN** 状态回到 `pending` 并累计一次尝试

#### Scenario: 死信
- **WHEN** 尝试次数达到上限仍失败
- **THEN** 状态为 `failed`，不再被 worker 领取

### Requirement: 孤儿文件清理
系统 SHALL 定期清理存储目录中"库内无记录且超过保留时长"的文件，并记录清理数量。

#### Scenario: 清理残留
- **WHEN** 存储目录存在无库记录的文件且已超过保留时长
- **THEN** 文件被删除，审计记 `cleanup removed=N`

#### Scenario: 不误删在用文件
- **WHEN** 文件仍被某个文档引用
- **THEN** 清理任务保留该文件
