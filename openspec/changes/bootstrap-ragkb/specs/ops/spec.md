## ADDED Requirements

### Requirement: 存活探针
系统 SHALL 提供 `GET /healthz`，仅表示进程可响应；SHALL NOT 在该探针中探测数据库或下游，避免依赖未就绪时被误判为宕机。

#### Scenario: 进程存活
- **WHEN** 运维请求 `/healthz`
- **THEN** 返回 200，且响应包含 `status=UP`

#### Scenario: 无数据库启动
- **WHEN** 数据库不可用但进程已启动
- **THEN** `/healthz` 仍返回 200，就绪状态由后续独立探针表达
