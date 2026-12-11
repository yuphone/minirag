# 任务清单：auth-alignment

## 1. 审计保留期
- [x] 1.1 默认改为 365 天，最小 365（配置更小则抬回并告警）
- [x] 1.2 单测按 365 天清理 400 天前的记录
- [x] 1.3 文档与配置注释同步

## 2. 首个管理员
- [x] 2.1 V7：`app_user.must_change_pw`
- [x] 2.2 启动引导：环境变量口令或随机口令，只在日志打印一次
- [x] 2.3 登录返回 `mustChangePassword`
- [x] 2.4 拦截器：未改密只放行改密与登出（403 `password_change_required`）
- [x] 2.5 改密接口：校验当前口令、新口令 ≥10 位、成功后轮换全部会话
- [x] 2.6 改密页与前端跳转
- [x] 2.7 启动自检：拒绝已知默认口令（BCrypt 比对）
- [x] 2.8 文档移除具体管理员口令，改为说明环境变量与首改

## 3. 验证
- [x] 3.1 `mvn -B test -Dtest=AuthHardeningTest,AuthFoundationTest,PageAccessTest`：20 条全绿
- [x] 3.2 空库启动创建管理员并强制改密（端到端）
- [x] 3.3 默认口令账号存在时启动被拒
