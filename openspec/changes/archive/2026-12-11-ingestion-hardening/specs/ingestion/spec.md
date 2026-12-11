## ADDED Requirements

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
