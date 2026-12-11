# 设计：bootstrap-ragkb

## 结构
```
server/
  pom.xml
  src/main/java/com/ragkb/ServerApplication.java
  src/main/java/com/ragkb/api/HealthController.java
  src/main/resources/application.yml
  src/main/resources/db/migration/V1__baseline.sql
  src/test/java/com/ragkb/api/HealthControllerTest.java
.github/workflows/ci.yml
```

## 关键决定
1. **`/healthz` 不探数据库**：存活与就绪分开；就绪探针等有业务表后再加，避免"库没起来就判死"。
2. **Flyway 先只建 schema**：业务表由各自能力变更引入，避免 bootstrap 里偷偷长出业务模型。
3. **配置只从环境变量读**：仓库里不存密钥；CI 不需要任何密钥即可通过。
4. **测试用 `@WebMvcTest`**：不加载数据源，保证 CI 无数据库也能跑。

## 风险
- Flyway 在无库启动时会失败：默认 `spring.flyway.enabled=true`，本地无库需显式关闭（配置项已在 yml 注释说明）；
- 生产 schema 命名与 Spike 的 `public` 不同，迁移时需确认搜索路径。
