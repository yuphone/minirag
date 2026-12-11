# 任务清单：web-console-internal

- [x] 登录页 + 工作台路由（未登录 302）
- [x] 资料列表 / 上传 / 回执 / 状态轮询（pending、processing 自动刷新）
- [x] SSE 提问：POST + fetch 流解析，逐 token 追加
- [x] done 前显示"引用校验中"并禁用反馈；correction/refusal 整段替换
- [x] 引用可点开（走 `/api/v1/citations/{docId}/{seq}`）
- [x] 反馈按钮（幂等，409 提示"已反馈过"）
- [x] 发布/下线入口仅管理员渲染；接口 403 兜底
- [x] XSS：textContent + CSP 头 + nosniff
- [x] 测试：页面 200、未登录跳转、客户无发布区、CSP 头、三条旅程（上传→提问→引用→反馈；发布→客户可见；下线→客户不可见）
- [x] UI 浏览器实测：见 `docs/evidence/smoke-2026-12-11/README.md`（登录/上传/提问/引用/反馈/发布/下线，6 张截图；文件选择器用 DataTransfer 注入，提交与入库为真实链路）
