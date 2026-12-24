# 3.2 · 单次派发下的协议适配

## Context

TaskPlan.digest 已区分 Chat 两种模式，ChatRequest.Scope.endpoint、请求体、Grants.Lease.authorize 和 ChatAccess 目前固定 Chat 路径与 Bearer。StreamResponse 同时处理 SSE 分帧和 Chat 语义，UsageObserver 对第二份声明即判冲突。TaskWorker 已在 intent 提交后派发，结算重试在派发之外。V001 尝试表只记录成功答案的三项用量，V002 用 JSON 保存测量。

## Goals / Non-Goals

用户已确认只开放可信后端任务。一个显式计划绑定一个协议、一个原始模型和一次请求。旧构造入口、浏览器和演示保持 Chat。复用 3.1 的单次执行、故障隔离和计时规则。范围不含 SDK、非流式新协议、外部工具执行、跨轮上下文、计费价格和 3.3–3.6。

## Decisions

### 1. 计划先选协议，凭据随目标绑定

在 TaskPlan 和内部请求中加入封闭协议枚举，旧构造器显式委托 Chat。保留原摘要字段顺序、长度编码、chat.completions 和 chat.completions.stream.v1 原值。新模式使用独立版本标识 responses.stream.v1 和 messages.stream.v1，固定参数或版本改变时升级标识。同键不同协议冲突，密钥不进摘要。拒绝未知值和新增协议的非流式组合。EvaluationEndpoint 固定原 Chat 计划，无新增客户端选择入口。

Scope 在所有者、任务和规范化根地址之外绑定协议，派发前同时校验。版本路径由调用方提供，根地址只去除一个尾斜杠，新模式拒绝三种完整调用端点及非法根地址。避免根据模型猜协议或在拒绝后探测另一端点，这会扩大授权范围和费用。

### 2. 保留一条受限传输链

TaskWorker → RequestStrategy / SingleModelStrategy → ChatAccess → 所选协议适配器 → ObservationSession → 原有结算。策略只派发一次。适配器负责端点后缀、请求体、受控认证方式与流语义。共享层持有授权和连接，完成公网 DNS、对端、TLS、禁止跳转、总时限、64 KiB 请求和 1 MiB 响应限制。避免复制三份网络实现或引入默认重试的客户端。

| 模式 | 后缀与认证 | 单轮文本参数 |
| --- | --- | --- |
| Chat | 原路径及 Bearer | 保留原参数与非流式路径 |
| Responses | /responses，Authorization Bearer | 原始 model、input 字符串、stream=true、store=false、max_output_tokens=256 |
| Messages | /messages，x-api-key，anthropic-version 2023-06-01 | 原始 model、单条 user 消息、stream=true、max_tokens=256 |

后两者的上限为本次短文本样本的建议默认值，不能保证足够生成可见正文。Messages 选择固定版本的标准内容块格式，暂不兼容其他版本、Beta 流和替代认证。认证值仅由租约在首次写前生成一次，按白名单安装且 finally 移除对应头，禁止双头、捎带 Chat 选项及重试。store=false 不构成对中转站留存行为的保证。

### 3. 共用分帧，分别判定终态

从 StreamResponse 抽出单读取者 SSE 分帧，保留 BOM、CR/LF、UTF-8 跨批、多行 data、注释和字节上限。按空行提交事件，逐帧处理，禁止预读下一批改变时刻。新协议以 JSON type 路由，具名 SSE event 与 type 同时存在时须一致，默认 message 可省略。损坏的完整事件、已知事件非法顺序或跨响应串流为明确协议失败。忽略无害未知扩展，未知输出类别保守标记非文本。Chat 继续使用自身的 [DONE]、首选项及用量规则。

| 协议 | 正文与结构 | 整次判定 |
| --- | --- | --- |
| Responses | 从 response.created 绑定响应标识，按 output_index、item_id、content_index 跟踪助手消息和 output_text 部分，按事件顺序只追加 delta。排除推理、拒答、调用参数、done 全文及终态快照 | response.completed 且嵌套 status=completed、标识一致、结构闭合、有正文才成功。response.failed、response.incomplete、error 分别明确失败，局部 done 不结束请求 |
| Messages | message_start 校验 assistant 与模型，按索引校验块开闭。只接收 text 块的 text_delta，thinking、signature、工具 JSON 等只作非正文，ping 不改变时间 | message_delta 保留停止原因，message_stop 时要求块闭合且 stop_reason 为 end_turn 或 stop_sequence，并有正文。截断、需工具、暂停、拒答或不支持的原因均明确失败，error 立即失败 |

采用单轮文本成功标准。明确失败用固定枚举区分上游错误、未完成、截断、需续轮、拒答及协议错误，不保存任意错误字符串。合法正常结束但无正文记 NO_VISIBLE_TEXT。明确响应均 USED。缺整次终态的 EOF 为 UNKNOWN / HELD，按实体字节区分 EMPTY_BODY 和 INCOMPLETE_STREAM。超时、取消、超限沿用原分类。新协议若仅出现 Chat 哨兵，不将其当成功证据，孤立哨兵忽略后按 EOF 判定。接入层做完授权和安全检查才发布唯一 Terminal。

### 4. 协议原生计数先收敛，再交给观察项

每次尝试各自维护有界用量状态。协议阶段性更新属于同一份声明的组成部分，直接将每帧送给 UsageObserver 会误报冲突。适配器一次解析字段，在正常、错误、断流、超时或取消出口统一冻结一次，先发布至多一个脱敏 Usage，再完成观察。未收到声明则不发布。Chat 继续逐声明处理，禁止全局关闭重复检测。

| 来源 | 归一化规则 |
| --- | --- |
| Responses | 取终态 response.usage 的 input_tokens、output_tokens、total_tokens、output_tokens_details.reasoning_tokens。缓存为输入子集，推理为输出子集。校验总和及子集范围，初始空 usage 忽略。失败终态可保留合法部分证据 |
| Messages | 从 message_start.message.usage 获取输入分项和初始输出，逐次按字段更新 message_delta.usage。输出为累计值，允许相同或增加，最后合法更新为候选最终值。回退或非法更新锁定冲突，保留可信部分值，失信字段不填最终值。输入分项重复必须一致，缺字段不清空此前同一声明已知值 |
| Messages 输入与速度 | 三个输入分项 input_tokens、cache_creation_input_tokens、cache_read_input_tokens 齐全才安全相加，缺失不补零。没有上游总计则 totalTokens 为空，不把输入加输出冒充声明。思考数缺失保持未知，因此即使纯文本也不估算 Token 速度 |

逐项拒绝负数、小数、溢出和错误类型，计算总和前检查溢出。冲突不因后来合法值清除。缺失或冲突不覆盖独立的字符指标。字符速度、端到端 Token 估算及 OBSERVER_ERROR 按 3.1。对于未决中断，只保留观测到的部分值，无成功答案、最终速度或尝试表答案用量。

### 5. 证据、结算和回退

成功内部答案沿用协议、请求模型、安全返回模型和用量字段。新增协议的测量摘要在现有 JSON 中增补可选的受控协议标识、输入分项、最后观察输出和完整性标记，区分部分快照与最终声明。旧 JSON 缺扩展时按原 Chat 读取，不改 Chat 浏览器输出。成功答案、测量和尝试表共有值出自同一冻结结果。仅保存受控分类和计数，不落原始模型字符串、地址、事件、响应 ID、认证头或正文。新协议未发送和早期失败也由任务计划携带协议标识，MQ 仍只传任务号与版本。

跨正文片段和块连续检查污染，返回模型和用量等拟交付字段沿用原安全检查。发现回显锁定 UNSAFE，明确响应记 USED，未决记 HELD。里程碑仅沿用已提交脱敏进度。授权丢失、结算回滚与重投复用原状态机，禁止重放。

## Risks / Trade-offs

- 兼容站点可能删去结构事件或改写用量。使用严格的原生样本区分协议错误和未决中断，不静默降级。用第二套异常样本验证无误判。
- 旧读取器可能拒绝扩展 JSON。先验证双向读取，再开放新计划。协议分类字段只允许固定枚举，禁止引入原文。
- 实际网络分包不稳定。精确时间与速度由可控时钟验证，HTTPS 和队列验收只检查请求数、证据、顺序和结算。

## Migration Plan

先部署兼容旧摘要的读取能力并验收旧 Chat 摘要与任务，再启用内部新计划。无需改表、重建队列或迁移历史任务。回退时停止受理新协议，排空在途任务或保留未决状态，保留兼容读取能力，禁止旧执行器将新任务按 Chat 重发。

## 协议依据

- [OpenAI 请求参数](https://developers.openai.com/api/reference/resources/responses/methods/create)与[流式事件](https://developers.openai.com/api/docs/guides/streaming-responses)用于核对请求、正文增量和整次终态。[Token 计数说明](https://developers.openai.com/api/docs/guides/token-counting)用于区分输出计数与可见字符。
- [Anthropic 版本说明](https://platform.claude.com/docs/en/api/versioning)、[Messages 请求及用量](https://platform.claude.com/docs/en/api/messages/create)与[流式事件](https://platform.claude.com/docs/en/build-with-claude/streaming)用于核对内容块、停止原因与累计输出。固定版本、上限及单轮成功条件为本项目选择。
