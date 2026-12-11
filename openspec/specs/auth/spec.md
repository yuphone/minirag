# auth 规格

## Purpose

所有访问者（内部成员与外部客户）一律账号授权，按"人 + 角色/分组 + 内容分级"判定可见范围，并为登录、检索、发布、下线、授权与导出留下可追溯的审计记录。

## Requirements

### Requirement: 一律登录
系统 SHALL 要求所有访问者登录，不提供匿名访问、公开分享链接或免登录查看。

#### Scenario: 未登录访问
- **WHEN** 未携带有效会话访问任何内容接口
- **THEN** 返回 401，并记录一条 `query denied-unauthenticated` 审计

### Requirement: 可见性判定
系统 SHALL 在检索层（而非取回后过滤）执行权限判定：内部角色在 ACL 内可见全部内容；外部客户 SHALL 同时满足 ACL、内容分级为"可对外"、且已发布。

#### Scenario: 客户问到内部文档
- **WHEN** 客户提问，其答案只存在于内部文档
- **THEN** 返回结果中 internal 文档命中数为 0，且不透露该文档存在

### Requirement: 账号生命周期
系统 SHALL 支持开通、停用、删除三种操作，停用或删除后其可见范围与会话即时失效；仅管理员可调用账号管理接口，且不得停用或删除自己。

#### Scenario: 客户离场
- **WHEN** 管理员停用某客户账号
- **THEN** 该账号现有会话立即失效，后续请求返回 401

#### Scenario: 开通后即可登录
- **WHEN** 管理员以 `role=customer` 开通账号并设置合规口令
- **THEN** 新账号可立即登录，且只能访问已授权且已发布的外部资料

#### Scenario: 管理员操作自己
- **WHEN** 管理员尝试停用或删除自己的账号
- **THEN** 返回 400 `self_operation`，账号状态不变

#### Scenario: 越权管理账号
- **WHEN** 非管理员调用开通/停用/删除/解锁接口
- **THEN** 返回 403，并记一条 `denied-role` 审计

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

### Requirement: 登录与登出
系统 SHALL 提供登录与登出；登录失败与账号不存在 SHALL 返回同一 401，不区分原因。

#### Scenario: 口令错误
- **WHEN** 提交错误口令
- **THEN** 返回 401，审计记 `login denied`，响应不透露账号是否存在

#### Scenario: 登出
- **WHEN** 已登录用户登出
- **THEN** 当前会话立即失效，后续请求返回 401

### Requirement: 内容分级与按人授权
系统 SHALL 为每份资料记录可见性（内部 / 可对外），并按人授权；客户账号 SHALL 只命中"已对外发布"的内容。

#### Scenario: 客户命中内部文档
- **WHEN** 客户提问，答案只存在于内部资料
- **THEN** 命中数为 0，且不透露该资料存在

### Requirement: 发布与下线
系统 SHALL 仅允许名单内账号执行发布与下线，并记录操作人、时间与对象。

#### Scenario: 错误角色
- **WHEN** 内部普通成员调用发布接口
- **THEN** 返回 403，并记录 `publish denied-role`

### Requirement: 失败锁定与会话上限
系统 SHALL 在连续 5 次登录失败后锁定账号 15 分钟，并提供管理员解锁；会话 SHALL 在空闲 30 分钟后失效，且 SHALL 存在 12 小时的绝对上限。

#### Scenario: 连续失败
- **WHEN** 同一账号连续 5 次口令错误
- **THEN** 后续登录在 15 分钟内被拒绝，即使口令正确

#### Scenario: 绝对上限
- **WHEN** 会话持续活跃但已满 12 小时
- **THEN** 强制重新登录

### Requirement: 会话安全
系统 SHALL 使用高熵会话标识，库内只保存其哈希；登录成功 SHALL 换发新会话标识，停用账号 SHALL 立即删除其全部会话，过期会话 SHALL 被定期清理；Cookie SHALL 为 HttpOnly、SameSite=Lax，生产环境 SHALL 加 Secure。

#### Scenario: Session fixation
- **WHEN** 攻击者预置一个已知 SID 后诱导用户登录
- **THEN** 登录响应下发新 SID，旧 SID 不再对应任何有效会话

#### Scenario: 停用即时失效
- **WHEN** 账号被停用后继续使用原 SID 请求
- **THEN** 返回 401，且该账号无法再登录

#### Scenario: 过期清理
- **WHEN** 会话超过空闲或绝对上限
- **THEN** 会话行被删除，旧 cookie 不可用

### Requirement: 登录限流
系统 SHALL 对同一来源 IP 的登录尝试按窗口限流（默认 5 分钟 20 次），超限 SHALL 返回 429 并写审计；限流响应 SHALL NOT 透露账号是否存在。

#### Scenario: 连续撞库
- **WHEN** 同一 IP 在窗口内发起第 21 次登录
- **THEN** 返回 429 `rate_limited`，不再校验口令，审计记 `login rate-limited`

### Requirement: 演示账号隔离
生产环境启动时 SHALL 检查演示/冒烟账号是否存在，并 SHALL 检查账号是否仍在使用已知默认口令；命中任一条件即拒绝启动。测试环境 SHALL 可关闭该检查。

#### Scenario: 生产库残留冒烟账号
- **WHEN** 库中存在 `admin_smoke` 等演示账号且未启用测试 profile
- **THEN** 应用启动失败并输出明确的账号清单

#### Scenario: 已知默认口令
- **WHEN** 任一账号的口令仍是 `Passw0rd!` 等已知默认值
- **THEN** 应用启动失败并列出账号名（不回显口令）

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
