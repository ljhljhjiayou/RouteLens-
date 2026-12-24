# V0.3 · Responses 与 Messages 流式接入

## Why

现有任务把端点、认证和完成条件固定为 Chat Completions。若直接套用 Chat 的结束标志与用量规则，其他协议的完整回答可能被误判为断流，合法的累计用量也可能被重复计算或判为冲突。

## What Changes

- 对应总规划 3.2。可信后端任务显式选择 OpenAI Responses 或 Anthropic Messages 进行单模型、单轮流式文本测评。旧调用默认 Chat，保留原有流式和非流式行为。
- 分别校验请求、正文、整次完成、明确失败及用量。复用 3.1 的主动策略、脱敏事件和独立观察，协议选择绑定幂等计划与临时授权。每次最多一次请求，不探测、不回退、不重试。
- 用两套独立的合成 SSE 样本和计数 HTTPS 夹具核对完成事件、Token 声明、异常结算与隔离。保留 Chat 回归基线。

## Capabilities

### New Capabilities

- [model-stream-protocols](specs/model-stream-protocols/spec.md) — 两种新增流式协议的出站契约、内容选择、终态与用量归一化。

### Modified Capabilities

- [evaluation-task-execution](specs/evaluation-task-execution/spec.md) — 补充内部任务的协议选择、幂等隔离、授权约束和跨协议单次结算要求。

## Impact

预计涉及 routelens-bootstrap 的 task、chat 模块、后端测试及使用说明。沿用已有队列、数据库表、进度订阅和观察契约。仅后端内部任务可选协议，浏览器提交、真实页面和免费演示继续使用 Chat。不涉及新协议的非流式调用、模型发现、批量、双端对照、预算、工具执行、自动续写或商业调用。

[设计方案](design.md) · [实施清单](tasks.md)
