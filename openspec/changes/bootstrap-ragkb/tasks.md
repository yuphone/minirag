# 任务清单：bootstrap-ragkb

- [x] 建 `server/` Maven 模块与目录结构
- [x] `application.yml` 从环境变量读 DB 配置，默认值仅本地
- [x] Flyway 基线 `V1__baseline.sql`（只建 schema）
- [x] `/healthz` 控制器 + 控制器测试
- [x] CI 工作流（JDK 18 + Maven，不连库）
- [x] 冻结 `api/openapi.yaml`（登录/上传/列表/提问/引用/反馈/探针）
- [x] 占位页（Thymeleaf `index.html` + `app.css`，明确"未接业务"）
- [ ] 部署脚本（systemd unit + Nginx 反代）——待服务器购买后
- [ ] 配置项清单与 `.env.example` 对齐（当前以 `docs/dev-environment.md` 为准）
