# model-stream-protocols Specification

## Purpose

为两种流式文本协议定义可复核的出站请求、可见正文、整次终止与用量证据，让内部测评在一次授权请求内区分协议成功、明确失败和未决中断，避免重复计数或推断缺失用量。

## Requirements

### Requirement: 按授权协议发送单轮请求

系统 SHALL 在调用方提供的 HTTPS API 根地址保留租户及版本路径，仅追加选定协议的端点。请求只携带对应认证、原始单模型标识和单条用户文本，启用流式，不发送 Chat 专属选项。系统 SHALL 沿用公网解析、实际对端与证书校验、禁止跳转、总时限和大小限制。

#### Scenario: Responses 请求
- **WHEN** 向根路径 /tenant/v1 发起 Responses 任务
- **THEN** 仅 POST /tenant/v1/responses，使用 Bearer 认证，正文含 model、input、stream=true、store=false 与 max_output_tokens=256，不传 x-api-key、messages 或 stream_options

#### Scenario: Messages 请求
- **WHEN** 向根路径 /tenant/v1/ 发起 Messages 任务
- **THEN** 仅 POST /tenant/v1/messages，使用 x-api-key 和 anthropic-version 2023-06-01，正文含 model、单条 user messages、stream=true 和 max_tokens=256，不传 Authorization、input 或 stream_options

#### Scenario: 非公网与跳转
- **WHEN** 解析或连接校验不通过，或首站返回重定向
- **THEN** 校验失败不交付请求或密钥，重定向只记录首站拒绝，目标站零请求，不能换认证头重试

### Requirement: Responses 的正文与整次终止

系统 SHALL 仅累计本次响应助手消息的 response.output_text.delta，有效正文与一致的 response.completed 成功终态同时存在才判成功。推理、拒答、工具参数及完成快照不得作为增量正文。

#### Scenario: 多段正文与重复快照
- **WHEN** response.created 后先出现推理项，随后助手消息有两段正文增量，文本和输出项 done 事件及 response.completed 中再次带有全文
- **THEN** 仅两段增量各计一次，首文本来自第一个有效增量，推理只影响非文本证据，不等待 [DONE]，成功记 USED

#### Scenario: 明确失败或未完成
- **WHEN** 已有部分正文后收到 response.failed、response.incomplete 或 error
- **THEN** 分别保留失败、明确未完成或错误事件的受控原因，均为 RECEIVED / USED，无成功答案及速度，不自动续写

#### Scenario: 局部结束后断流
- **WHEN** 收到 response.output_text.done 或 response.output_item.done 后 EOF，未取得整次终态或其他明确结果
- **THEN** 保留部分计时与字符，记 INCOMPLETE_STREAM、UNKNOWN / HELD，不以局部结束确认成功

#### Scenario: 终态矛盾
- **WHEN** response.completed 中的状态与成功矛盾或响应标识与本次已知标识冲突
- **THEN** 明确协议失败，记 RECEIVED / USED，不交付答案

### Requirement: Messages 的内容块与整次终止

系统 SHALL 按 message_start、带索引的内容块、message_delta 和 message_stop 校验单条消息。只累计已打开文本块的 text_delta。成功要求全部块已闭合、具有有效正文、正常停止原因和 message_stop。

#### Scenario: 混合内容块
- **WHEN** thinking、工具和两个文本块依次开闭，穿插 ping、签名或工具参数，最终 stop_reason 为 end_turn 并收到 message_stop
- **THEN** 仅统计两个文本块的正文，思考和工具只形成类别证据，心跳不刷新时限，不等待 [DONE]，成功记 USED

#### Scenario: 局部停止与流内错误
- **WHEN** 在 content_block_stop 或带 stop_reason 的 message_delta 后断流，或在 HTTP 200 中收到显式 error
- **THEN** 无明确结果的断流为 UNKNOWN / HELD，显式错误为 RECEIVED / USED，均不提供成功答案或速度

#### Scenario: 非正常停止
- **WHEN** message_stop 到达但停止原因为 max_tokens、tool_use、pause_turn、refusal 或其他不支持的值
- **THEN** 区分截断、需工具或续轮、拒答及其他异常停止，记明确失败与 USED，禁止执行工具、补发或续轮

#### Scenario: 块序列损坏
- **WHEN** 增量索引未打开、块已关闭仍追加、块类型不符，或 message_stop 时块未闭合或缺少停止原因
- **THEN** 记明确协议失败与 USED，不拼接非法正文

### Requirement: 协议原生用量归一化

系统 SHALL 区分最终声明和累计快照。计数须为可表示的非负整数，非法值留空并标记冲突。只保留安全的声明证据，不把部分值当最终总量，不填补未知思考量。速度沿用现有多批次和有效时间窗口要求。

#### Scenario: Responses 终态声明
- **WHEN** 终态 response.usage 声明输入 10、其中缓存 4、输出 13、其中推理 0、总计 23，纯正文在 800 ms 和 1300 ms 分两批到达
- **THEN** 输入 10、完成 13、总计 23，缓存和推理不再相加，满足其余条件时估算为 10 Token/秒；若推理非零或未知则保留声明但不估算

#### Scenario: Messages 累计更新
- **WHEN** message_start.message.usage 声明 input_tokens=10、缓存创建 2、缓存读取 3、初始输出 1，后续 message_delta.usage.output_tokens 依次为 5、5、13 并正常停止
- **THEN** 保留输入分项，完整输入合计 15，最终输出 13，合法递增与相同快照不冲突，不累加为 24，不补造上游总量或零思考，Token 速度为空

#### Scenario: 证据不足或冲突
- **WHEN** 缺失用量、输出累计回退、同一输入分项矛盾、计数非法或 Responses 总量不一致
- **THEN** 无用量记缺失，异常声明记冲突，受影响值不作可靠估算，成功且时间充分时仍可给出字符速度，不改额度

#### Scenario: 仅有部分用量
- **WHEN** Messages 只有初始输出计数而未给最终输出更新，或任一协议收到部分声明后断流
- **THEN** 区分已知部分值和缺失最终值，不使用初始值冒充最终输出，断流不构造成功答案，两种速度均为空

### Requirement: 流式边界与计时

系统 SHALL 只读一次受限事件流，以完成分帧的读取批次记录有效正文，忽略无害扩展和心跳，不以其他协议的标志代替整次终态。已开始的观察只按最终分类收尾一次。

#### Scenario: 拆包、同批与未知事件
- **WHEN** UTF-8 字符和事件分隔符跨批次，同批完成多条正文事件，穿插注释及未知扩展事件
- **THEN** 有效字符不重计，同批合并，未识别事件不能提供正文、用量或终态，单批不估算速度

#### Scenario: 空体、无正文与限制
- **WHEN** 合法响应头后实体零字节正常 EOF、正常终止却没有有效正文，或发送后超时、取消、超限且无明确结果
- **THEN** 空体记 EMPTY_BODY 与 HELD，正常结束无正文记 NO_VISIBLE_TEXT 与 USED，其余未决情形保留各自原因与 HELD，均不补造缺失时刻或速度
