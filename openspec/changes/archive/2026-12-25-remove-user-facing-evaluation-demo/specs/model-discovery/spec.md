## MODIFIED Requirements

### Requirement: 单端目录授权

系统 SHALL 仅在本机真实测评接口接受同源、有效会话和防伪校验通过的显式目录授权。每次只向所选端的 HTTPS 根路径追加一次 /models 并最多 GET 一次，不发送模型提示词，不触发推理、任务、额度变动或自动重试。

#### Scenario: 按协议选择认证
- **WHEN** 分别以 Chat Completions、Responses、Messages 授权查询 /tenant/v1/ 下的目录
- **THEN** 各次只访问 /tenant/v1/models，前两者仅用 Bearer，Messages 仅用 x-api-key 并携带 anthropic-version 2023-06-01，不携带另一端的凭据

#### Scenario: 无授权或目标不安全
- **WHEN** 缺少确认、会话失效、伪造所有者、夹带演示或场景字段、根地址已是完整端点，或公网解析、实际对端、证书校验不通过
- **THEN** 不交付凭据或目录请求，返回受控错误，不自动改用其他协议、地址或认证

#### Scenario: 首站跳转
- **WHEN** 首站返回任意重定向
- **THEN** 不跟随，首站最多一次请求，后续目标零请求
