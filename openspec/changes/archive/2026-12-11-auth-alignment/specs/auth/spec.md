## MODIFIED Requirements

### Requirement: 审计
系统 SHALL 记录登录、检索、发布、下线、授权变更、导出六类操作，字段包含操作者、动作、对象、结果、时间；审计表 SHALL 只允许追加，应用账号 SHALL NOT 具备 UPDATE/DELETE 权限，并按保留期清理；保留期 SHALL NOT 少于 365 天（12 个月）。

#### Scenario: 拒绝也要留痕
- **WHEN** 非管理员尝试发布
- **THEN** 返回 403，且审计中存在 `publish denied-role`

#### Scenario: 篡改被拒
- **WHEN** 应用账号尝试 UPDATE 或 DELETE `audit_log`
- **THEN** 操作被拒绝，已有记录不变

#### Scenario: 保留期清理
- **WHEN** 清理任务处理超过保留天数的记录
- **THEN** 只删除超过 365 天的记录，保留期内记录完好

#### Scenario: 配置过短
- **WHEN** 部署把保留期配成小于 365 天
- **THEN** 启动告警，实际仍按 365 天执行

### Requirement: 演示账号隔离
生产环境启动时 SHALL 检查演示/冒烟账号是否存在，并 SHALL 检查账号是否仍在使用已知默认口令；命中任一条件即拒绝启动。测试环境 SHALL 可关闭该检查。

#### Scenario: 生产库残留冒烟账号
- **WHEN** 库中存在 `admin_smoke` 等演示账号且未启用测试 profile
- **THEN** 应用启动失败并输出明确的账号清单

#### Scenario: 已知默认口令
- **WHEN** 任一账号的口令仍是 `Passw0rd!` 等已知默认值
- **THEN** 应用启动失败并列出账号名（不回显口令）

## ADDED Requirements

### Requirement: 首个管理员与强制改密
库中没有任何管理员时，系统 SHALL 创建首个管理员：口令取 `RAGKB_INITIAL_ADMIN_PASSWORD`，未提供则生成随机口令并在日志中仅打印一次；两种情况 SHALL 标记首次登录必须改密。首次登录后，除改密与登出外的接口 SHALL 返回 403 `password_change_required`；改密成功后 SHALL 清除标记并轮换该账号全部会话。

#### Scenario: 空库首次启动
- **WHEN** 库中没有任何 admin 且未配置初始口令
- **THEN** 启动创建一个带强制改密标记的管理员，随机口令只在日志出现一次

#### Scenario: 未改密访问
- **WHEN** 初始管理员未改密就调用资料接口
- **THEN** 返回 403 `password_change_required`

#### Scenario: 改密完成
- **WHEN** 管理员用当前口令和合规新口令完成修改
- **THEN** 旧会话全部失效，新会话可正常访问，审计记 `password.change ok`
