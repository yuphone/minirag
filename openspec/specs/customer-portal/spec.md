# customer-portal 规格（外部客户门户）

## Purpose

给已签约客户一个只读门户：登录后查看已对外发布的手册并提问，回答必须带可核对引用，且不得出现任何内部资料。

## Requirements

### Requirement: 客户登录
门户 SHALL 只允许已开通的客户账号登录，且账号与其所属客户绑定。

#### Scenario: 未开通账号
- **WHEN** 未开通的账号尝试登录
- **THEN** 拒绝，且提示不区分"无此账号"与"密码错误"

### Requirement: 只读可见范围
门户 SHALL 仅展示已对外发布的内容；不得出现内部资料，也不得提示其存在。

#### Scenario: 越权提问
- **WHEN** 客户提问，答案只存在于内部资料
- **THEN** 返回"资料中没有"，不返回任何内部片段或标题

### Requirement: 带引用回答
门户 SHALL 在回答中给出可点开的引用，引用 SHALL 只指向已对外发布内容。

#### Scenario: 引用核对
- **WHEN** 客户点开引用
- **THEN** 展示对应片段与所属手册标题

### Requirement: 免责与时段提示
门户 SHALL 明确提示非承诺时段与"回答仅供参考、以手册为准"。

#### Scenario: 非工作时间
- **WHEN** 客户在非工作时间提问
- **THEN** 界面提示当前不承诺服务时段

### Requirement: 对外发布门
门户 SHALL NOT 在 §6.5 的对外发布 gate 未通过时对外可用。

#### Scenario: gate 未过
- **WHEN** 性能复测或召回门槛未通过
- **THEN** 门户保持关闭，不对外提供入口
