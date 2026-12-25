# RouteLens 后端

## 本机计划预览（3.3）

单端 1–5 行，双端逐行配对，最多 10 项。预览不需要凭据，不查 DNS、不派发。按次填币种与单价，按百万 Token 填币种、两项单价和两项预计用量。每格可覆盖默认用量，零值有效。A 每次 0.02 USD，B 每百万输入 2、输出 8 USD，输入 1000、输出 200 时，B 为 0.0036 USD，合计 0.0236 USD。缺必需字段整项未知，分币种列已知小计。手填估算不含缓存、倍率或目录查询费用，无实际费用封顶。Chat 未设显式输出上限，另两协议为 256。

本机真实模式使用同源会话、X-RouteLens、X-CSRF 和 JSON POST。下例只说明结构，地址及凭据为合成样本。

- /api/evaluation/models 另带新 UUID 的 Idempotency-Key，示例 `{"root":"https://relay.example/v1","protocol":"CHAT","secret":"fixture-only","confirmed":true}`。确认后仅向对应端 GET /models 一次，凭据不复用。目录可能被站点记录或计费。成功例 `{"status":"AVAILABLE","reason":"OK","ids":["m"],"partial":false}`。PARTIAL 仅展示部分，EMPTY、INVALID、UNAVAILABLE、UNSAFE 分别为空、无效、访问失败和敏感回显，可直接手填。首页最多 200 项，10 秒总时限，1 MiB 上限。每会话 2、全局 8 并发。会话内最多记录 256 次意图、进程 4096 次，满时 429。重复 ID 返回 IN_PROGRESS 或 ALREADY_HANDLED，不恢复旧结果；改目标或协议 409。重新查询需重新授权并生成新 ID。
- /api/evaluation/plans/preview 示例 `{"planVersion":1,"promptVersion":1,"mode":"SINGLE","a":{"root":"https://relay.example/v1","protocol":"CHAT"},"rows":[{"a":{"model":"m"}}]}`。结果 total.requests 为 1、total.unknown 为 1，known 为空。仅接受 64 KiB 内的请求，预览不表示模型可调用。

前端和后端应配套更新。旧服务不支持新入口时，页面提示检查版本，不要改投单次执行。无需迁移数据库。回退前排空在途请求，恢复配套前后端和原代理配置，保持旧演示服务关闭，不回滚任务与预算记录。参见[开发验收指南](../docs/evaluation-testing.md)。

## 构建

在仓库根目录执行以下命令。使用 JDK 21、Maven 3.9.4 或更高版本，首次构建需要访问 Maven 仓库。通过 `mvn -version` 确认 Maven 使用 Java 21，开发验证环境为 Temurin 21.0.11 和 Maven 3.9.4。若版本不符，请检查 JAVA_HOME。

| 工程 | 职责 |
| --- | --- |
| [routelens-parent](pom.xml) | 聚合子模块，统一 UTF-8、Java 21、依赖与插件版本 |
| [routelens-common](routelens-common/pom.xml) | 普通 Java 库，只放跨模块共享类型，不依赖 Spring 或业务模块 |
| [routelens-bootstrap](routelens-bootstrap/pom.xml) | 唯一可执行应用，依赖 common，装配 Web 与健康检查 |

新增业务模块时在父 POM 中登记，由 bootstrap 装配。禁止业务模块反向依赖启动模块。用 `mvn -f backend/pom.xml dependency:tree` 检查依赖方向。

为兼容产品规划暂用 Spring Boot 3.5.16。[该系列已结束开源维护](https://spring.io/blog/2026/06/25/spring-boot-3-5-16-available-now/)，上线前应核对 RocketMQ、XXL-Job 的兼容性并确定受维护的版本方案。

## 构建与启动

在仓库根目录运行以下 PowerShell 命令。无需预先安装 common，也无需 API Key、数据库、Redis、RocketMQ 或 XXL-Job。

```powershell
mvn -f backend/pom.xml clean verify
java -jar backend/routelens-bootstrap/target/routelens-bootstrap-0.1.0-SNAPSHOT.jar
```

构建应显示三个工程均为 SUCCESS。只部署上述可执行 JAR，common 已包含在其中。启动后在另一个终端检查健康状态。

```powershell
Invoke-RestMethod http://localhost:8080/actuator/health
```

正常返回 HTTP 200，JSON 仅含 `{"status":"UP"}`，表示应用本身可响应。管理发现页和 env、configprops、beans 均返回 404。

在启动终端按 Ctrl+C 停止。若提示端口已占用，可在新 PowerShell 会话中改用 18080，检查时相应替换 URL 中的端口。

```powershell
$env:SERVER_PORT = '18080'
java -jar backend/routelens-bootstrap/target/routelens-bootstrap-0.1.0-SNAPSHOT.jar
```

关闭该会话或在停止应用后运行 `Remove-Item Env:SERVER_PORT` 恢复默认设置。

## V0.2 内部单模型调用

仅供后端可信任务执行方使用，无新增 HTTP 路由。示例根地址 https://relay.example/tenant/v1/ 配合模型 m-v1/group 和文本 hello，会构造 /tenant/v1/chat/completions 单条非流式请求。版本路径由调用方提供，禁止完整端点、查询、用户信息及编码路径。只接受单个字符串模型，JSON 最多 64 KiB。测试使用模拟站点，无需配置真实密钥。

授权仅在当前 JVM 有效，按用户或游客会话、任务和规范化根地址绑定，最多 256 条，5 分钟到期。登记接管并清空传入字符数组，调用一次后释放。重启需重新授权，不将密钥交给队列。取消无法撤销上游已收到的请求。

### 发送结果与检查

使用 ChatAccess.register 取得随机引用，再以相同 Scope 和引用执行 execute，主动终止调用 cancel。Scope.owner 由可信调用方区分 user 与 guest。输入构造或授权登记不合法时抛出固定参数错误，容量不足时拒绝登记。仅在执行时解析目标，不支持配置代理或自动重发。

| 状态 | 含义 |
| --- | --- |
| UNSENT | 发送前已拒绝或缺少授权 |
| RECEIVED | 收到响应，需结合 reason 判断。仅 OK 提供文本 |
| UNKNOWN | 可能已发出但未完整处理，保留已知 HTTP 状态，不推断零费用 |

计数缺失或异常为 null，模型名和用量仅代表上游返回值。调用方不得将 Answer 原文写入日志。认证失败、权限、限流、跳转及上游错误分开返回。DNS 3 秒，连接和 TLS 各 5 秒，读取空闲 10 秒，总时限 30 秒，响应最大 1 MiB。仅使用可直达的 HTTPS 域名与简单路径，所有重定向均拒绝。

地址策略按 2026-12-23 查阅的 IANA [IPv4](https://www.iana.org/assignments/iana-ipv4-special-registry/iana-ipv4-special-registry.xhtml) 和 [IPv6](https://www.iana.org/assignments/iana-ipv6-special-registry/iana-ipv6-special-registry.xhtml) 特殊用途表保守排除整个特殊前缀。部署前复核表和网络出口隔离。完整构建在测试目录使用 JDK keytool 生成临时证书，模拟解析仅连接回环，生产无放行配置。

## V0.2 流式测量

Chat 计划的 stream 默认 false。显式 true 时仅请求一次，要求 stream_options.include_usage，拒绝后不回退。计时从写请求前开始，排除排队、建连与握手。firstByteNs 为首次读取到解密响应数据的相对纳秒数，firstTextNs 为首个完整有效正文事件的相对时间。按 Unicode 码点排除空白、控制、格式字符。

示例中首字节 100 ms、首批正文 800 ms 共 3 字、末批 1300 ms 新增 5 字、1600 ms 结束。字符速度为 5 ÷ 0.5 = 10 字符/秒。若上游自报 13 个完成 Token 且明确零思考、无其他非文本或计数冲突，端到端估算为 13 ÷ 1.3 = 10 Token/秒，包含首段等待。单批、零间隔或失败时两项均空。用量证据不足只留空 Token 速度。非流式标记不适用。

流式成功需要索引 0 的有效正文、结束原因和完整 [DONE]。明确的 HTTP 拒绝、错误事件、完整坏事件或错误媒体类型按 RECEIVED 失败。缺少 [DONE] 即断开、超时、取消或超过 1 MiB 且无确定结果时按 UNKNOWN 保留占用。总时限 30 秒，心跳不续期。密钥跨事件回显时拦截结果，禁用原始报文日志。

### 浏览器报告字段

任务快照只提供 taskId、state、events、cursor 与终态 report。阶段时间 elapsedNs 和 measurement 中 firstByteNs、firstTextNs、lastTextNs、endNs 均是从首次写请求前起算的相对纳秒，页面除以 1,000,000 展示毫秒。created、updated 是任务时间。report 的 httpStatus、reason、totalTokens 分别为已知上游状态、受控原因和声明总用量。limit、used、occupied 为次数，UNKNOWN 保留一次待核实，不能据此推算账单。

measurement 提供 version、characters、firstCharacters、batches、charactersPerSecond、completionTokens、reasoningTokens、nonText、conflict、estimatedTokensPerSecond、tokenSource。characterReason 和 tokenReason 解释缺失值，如 SINGLE_BATCH、ZERO_INTERVAL、NO_USAGE、CONFLICT、NON_TEXT_OR_UNKNOWN。NO_VISIBLE_TEXT 表示完整结束但没有正文，EMPTY_BODY 表示零字节 EOF，INCOMPLETE_STREAM 表示输出未正常结束。失败不计算速度，空值不补零。报告不保存原始线路、密钥、提示词或回答。

## 内部单轮流式任务（3.2）

可信调用方在 TaskPlan 末尾显式传入 Protocol.RESPONSES 或 Protocol.MESSAGES，stream 必须为 true。同一所有者和幂等键不能切换协议。旧构造器和浏览器入口固定 Chat。示例根地址为 https://relay.example/tenant/v1，版本路径由调用方提供。以下两种模式均限制输出为 256 Token，无自动重试、工具执行或续轮。

| 协议 | POST 路径和认证 | 单轮请求示例 | 样本判读 |
| --- | --- | --- | --- |
| Responses | /tenant/v1/responses，Authorization Bearer | `{"model":"m","input":"hello","stream":true,"store":false,"max_output_tokens":256}` | 只计正文增量，整次成功需 response.completed。输入 10 含缓存 4，输出 13，总计 23 |
| Messages | /tenant/v1/messages，x-api-key 与 anthropic-version 2023-06-01 | `{"model":"m","messages":[{"role":"user","content":"hello"}],"stream":true,"max_tokens":256}` | 正常停止原因与 message_stop 同时需要。输入 10、创建缓存 2、读取缓存 3 合计 15，累计输出 1→5→5→13 取 13。未知思考量时不估算 Token 速度 |

ProtocolSamples 提供两套合成事件，NativeStreamTest 使用可控时钟核对正文和计数。Responses 纯文本样本在 800 ms 和 1300 ms 收到正文，明确推理为零时估算为 10 Token/秒。Messages 仅初始计数或未收到 message_stop 时保留部分证据，不能当作最终输出。两种协议都不能用 [DONE] 替代整次终态。

部署时先验证旧 Chat JSON 及带可选 evidence 的测量摘要均可读，再开放内部新计划。evidence 记录协议、输入分项、最近输出快照和是否有最终输出，缺扩展沿用 Chat。未决流只保留部分证据。回退先关闭新协议受理并排空在途任务，保留兼容读取能力，未决任务禁止以 Chat 重放。无需改表或重建队列。构建前请确认未占用运行中的 JAR，或复制父及两个模块的 pom.xml 和 src 到独立目录执行 clean verify。

## V0.2 任务模式

默认关闭，健康入口和单一 JAR 保持独立。仅单实例运行，停止旧实例后再启动。按中间件说明先初始化业务库及队列。显式设置 RL_TASKS_ENABLED=true、RL_TASK_DB_PORT、RL_TASK_MQ_PORT 和 RL_TASK_DB_PASSWORD（仅 app 的 APP_PASSWORD），地址固定本机回环。不要整体导入 .env。缺项、库版本或路由不可用时先修复再启用。

可信内部执行方使用 EvaluationTasks.submit 提交 TaskPlan，owner 采用 user 或 guest 前缀加冒号及内部 ID，不可传入认证令牌。一次新意图分配一个 UUID，重试必须沿用原键。所有者与键相同且规范化计划一致时返回原任务，密钥更换不续期，同键异参返回 IDEMPOTENCY_CONFLICT。默认版本 1、额度 1，显式 0 仅保存 LIMIT_REACHED。其他次数拒绝。通过 query 按所有者查询，非本人和不存在均不可见。提交后传入的密钥数组会被清空。

### 投递与故障核对

提交事务写入任务和 PENDING 事件，提交后唤醒投递器。PUBLISHING 租约 15 秒，异常退避 1–30 秒。SENT 表示 MQ 已返回，60 秒仍未消费可再投原任务。CLOSED 表示已领取或失效。积压时先查 MQ 路由、数据库和授权剩余时间。检查死信时核对任务状态，禁止人工重放未决调用。

消费先领取 CLAIMED，再将 SENDING 意图提交后调用上游。收到响应记 USED，确定未发送记 RELEASED，结果不明记 HELD。进程重启后 QUEUED 和 CLAIMED 失去授权转 NEED_AUTH，SENDING 转 UNKNOWN。按任务 ID 对照时间、状态和上游账单人工核实，未知不能推定零消费。当前不支持原地续权或自动解冻。停机先停内部提交、停止投递和拉取，限时等待在途结算。回退关闭任务模式再恢复兼容包，保留表和队列，不与旧实例重叠运行。

### 本机流式任务进度

先迁移至 V003。仅单实例任务模式同时设置 RL_TASKS_ENABLED=true、RL_PROGRESS_ENABLED=true 和 SERVER_ADDRESS=127.0.0.1 时启用进度订阅。默认不发布业务路由。请直接连接回环地址和显式端口，不通过代理、转发或跨域页面。关闭进度开关不影响流式任务和证据保存。

可信进程内以 ProgressEndpoint.issue(owner, task) 获取本人流式任务凭证。仅在内存中使用，5 分钟到期，revoke 或重启立即失效。不要把凭证写入 URL、命令行或日志。直接 GET /api/tasks/{taskId}/events，使用 Authorization Bearer 请求头。每次响应只包含当前任务的已提交阶段或白名单终态。accepted、sending、first_byte、first_text 和 terminal 按发生情况分配递增 id。客户端记住最后处理完成的序号，重连时放入 Last-Event-ID。已读完返回 204，游标错误 400，无效凭证 404，单任务超过 2 个或全局超过 16 个连接返回 429。10 秒空闲心跳没有序号，写入超过 3 秒结束订阅，断开不取消执行。

按下节准备独立环境后，可单独运行以下验收，测试会自动在随机回环端口启动真实 HTTP 服务、内部签发凭证、先订阅再投递模拟线路，读取首字节事件后断开，从序号 3 续传。核对成功和断流两个用例都执行，并查看控制台 Stream 计时摘要。

```powershell
mvn -f backend/pom.xml test "-Dtest=ChatAccessTest#streamFlow" "-Dsurefire.failIfNoSpecifiedTests=false"
```

### V0.2 本机页面

先完成 V003 与任务模式配置。仅在可信个人电脑上使用真实密钥。设置 SERVER_ADDRESS=127.0.0.1、RL_TASKS_ENABLED=true、RL_PROGRESS_ENABLED=true、RL_EVALUATION_ENABLED=true，使用上文的业务数据库与队列配置运行后端 JAR。在 frontend 执行 npm run dev，从[前端首页](http://localhost:5173/)进入真实测评，后端无需前端构建目录。仅使用仓库内置的本机开发代理。若需后端托管页面，请在 frontend 执行 npm run build，启动后端前将 RL_EVALUATION_DIST 设为 frontend/dist 的绝对路径，再访问 http://127.0.0.1:8080/evaluate。会话标识固定为 live。单次 POST /api/evaluation/tasks 仅接收 version、confirmed、root、model、secret。通过身份与防伪校验的旧场景载荷或夹带额外字段的提交返回 400，不派发。仅开发测试使用[模拟验收环境](../docs/evaluation-testing.md)。

页面会话限 30 分钟且重启失效，任务凭证限 5 分钟。仅当前标签页保存最近一次意图关联号、任务号与序号。丢失回执时只查询。会话失效后请核对上游记录，不要直接重测。真实模式确认后可能计费。停用前停止提交、核对在途任务，正常关闭应用，移除 RL_EVALUATION_ENABLED 和 RL_EVALUATION_DIST 后重启即可退回原联调模式，不删除数据，不重放待核实任务。关闭全部三项开关可回到仅健康检查。

### 显式集成验收

仅在专用测试项目中执行。验收会写入任务、消费业务消息并核对未完成状态，禁止连接共享库和日常队列。先按 [中间件指南](../deploy/middleware/README.md) 使用独立项目名执行 up、tasks 和 mq。停止其他任务实例。打开新 PowerShell 从仓库根目录执行以下命令，只传入三个所需配置，测试后关闭该窗口。

```powershell
foreach ($line in Get-Content deploy/middleware/.env) {
    if ($line -match '^APP_PASSWORD=(.+)$') { $env:RL_TASK_DB_PASSWORD = $Matches[1] }
    if ($line -match '^MYSQL_PORT=(\d+)$') { $env:RL_TASK_DB_PORT = $Matches[1] }
    if ($line -match '^MQ_PORT=(\d+)$') { $env:RL_TASK_MQ_PORT = $Matches[1] }
}
$env:RL_TASK_IT = 'true'
mvn -f backend/pom.xml clean verify
```

确认 TaskDatabaseTest 及 ChatAccessTest 的 queuedCall、reportFlow、streamFlow、nativeFailure 实际执行，无失败或跳过。RL_TASK_IT 只启用测试，应用运行请另开终端使用上文三个配置和 RL_TASKS_ENABLED。测试通过后用原项目名 stop。默认构建跳过需要独立环境的用例。

## V0.3 单实例测评并发

单次 POST `/api/evaluation/tasks` 仍须原会话、确认和幂等键。平台、所有者、任务、目标的执行上限依次为 4、2、1、2。平台、所有者、目标另可等待 16、4、8 项。目标按小写主机和有效端口合并。已受理项按最早符合条件的顺序提升，可能自动执行并产生费用。关闭页面不会取消。

- HTTP 202 返回原快照，例如状态 `QUEUED`、游标 1，凭任务号查询。等待不预留请求次数。
- 仅 HTTP 429 且正文为 `{"code":"TASK_CAPACITY"}` 表示容量不足、未受理、无任务，用户可稍后重新确认。
- 连接中断、503 或无标记的 429 无法确认受理结果。保留原键，只读 GET `/api/evaluation/submission`，未查到也不自动重提。上游 429 是已收到的响应，计一次已用。

编排在平台线程上复核请求，默认 2 线程、逻辑积压 4。仅受信进程内可调用 `runtime.dispatch.configure(1,1)` 模拟饱和，两个参数均限 1–4，缩容低于当前积压时整次拒绝。查看 `runtime.dispatch.stats()` 后用 `configure(2,4)` 恢复。被拒的编排工作由下一轮扫描补调。阻塞发布、单消息执行与确认使用虚拟线程，最多处理 4 条，含确认最多 8 条。用 `runtime.stats()` 区分处理与确认，用 `tasks.capacity.stats()` 查看业务峰值和排队统计，`waitNanos(id)` 仅保留最近 64 个领取样本。未领取、逐出或重启后为空。排队从受理确认计到领取提交，不计入线路测量。

等待项不发消息。取得执行位置 90 秒仍未领取时关闭原事件，快照返回 FAILED_UNSENT / DISPATCH_TIMEOUT，无尝试。五分钟临时授权剩余不足完整调用预算（默认 30 秒）优先记 NEED_AUTH。已启动的调用沿用原截止。发送结果不明保留 UNKNOWN / HELD，只核查原任务。

升级前停止入口，查 evaluation_task 的 QUEUED、CLAIMED、SENDING，核对未关闭 outbox、RESERVED 和 HELD，等待执行及 ACK 排空。正常关闭停止新派发并允许在途工作收尾 40 秒，超时撤销授权并中断。重启无法重建密钥，未发需重新授权，发送意图未决不得重放。确认旧进程退出、库版本兼容且无在途后才可按原配置恢复已核验的旧包，禁止双消费者并跑。隔离回归用 RL_TASK_IT=true 执行 ConcurrencyLoadTest（持续至少 60 秒）及 TaskDatabaseTest（含短不可见期重投）。

### V0.3 深度预算试算

POST /api/evaluation/plans/preview 保留 planVersion=1。版本 2 增加 depth（mode 为 QUICK、STANDARD、DEEP 或 CUSTOM，只有 CUSTOM 填 count 1–60）和 budget。例如一组双端快速共 10 位，每次输入 1000、输出 200，A 每次 0.02 USD，B 每百万输入 2、输出 8 USD。预计 5 × (0.02 + 0.0036) = 0.118 USD。预算如下时缺 0.018 USD。

```json
{"depth":{"mode":"QUICK"},"budget":{"requests":10,"input":10000,"output":2000,"durationSeconds":300,"concurrency":1,"amounts":{"USD":"0.10"}}}
```

省略 amounts 关闭金额控制。已知小计按币种分别计算，未知位不补零，缺口只反映已知下界。请求位沿用同一固定提示词。预览不调用目录、推理或建账。

任务模式要求 schema 1、2、3。按[迁移说明](../deploy/middleware/README.md)停受理、排空、备份，在隔离库验证 tasks 两次及原任务查询。旧程序不能连接升级库。已有新业务写入时只允许兼容修复，不回滚覆盖新账目。

#### 内部预算操作

只在可信任务模块内调用，浏览器不接受预算号或继续指令。使用原所有者、固定版本 2 计划和新的创建键调用 tasks.budgets.create(owner, creationKey, body)。返回的 budgetId 绑定有序格的请求指纹，缺估算或受控报价的格需更正后另建计划。对应单次 TaskPlan 必须使用同一端点、原模型、协议、固定提示词及版本、流式、一次上限和新提交键。

```java
var position = new BudgetBook.Position(budgetId, 1, "a", 1, null);
var taskId = tasks.submit(plan, temporaryKey, position);
var before = tasks.budgets.snapshot(owner, budgetId);
var delta = Map.of("requests", BigDecimal.ONE);
var trial = tasks.budgets.trial(owner, budgetId, delta);
var addition = tasks.budgets.add(owner, budgetId, additionKey, delta);
```

追加仅提高原维度，累计次数不可超过请求位数量。按原截止加时，不延长凭据。重复追加键返回原回执及当前汇总。已受理等待项在原授权内可自动提升，等待不预留。仅当本人确认继续当前 BUDGET_BLOCKED 项时，使用同一位置、原任务号作为 Position 的最后一项，另给新提交键和新凭据。旧键仅查询。已收到错误、成功、未知、凭据失效均不得继续。

只读核查用 snapshot 的 entries 和 ledger。按 requests、input、output、币种独立核算上限减已用、预留、冻结。未结算项数不参与调度。明确未发全部释放，明确响应含 429 计一次，可信输入输出分别按声明结算，其余沿用估算。冻结保留原预留，不能推定实扣。按量以单次报价精确重算，未知金额见 cells 中的 quote。超额结算先于发送意图提交时禁止放行，已经明确放行的在途调用仍可在时限内收尾。无需查询或复制密钥、目标或正文。

## 3.6 取消和额度

本人通过同源 POST `/api/evaluation/tasks/{id}/cancel` 提交空正文，不带查询参数。沿用会话 Cookie、Origin、X-RouteLens: 1、X-CSRF 和 Content-Type: application/json。成功读取返回 200 与原快照，只有状态 CANCELLED 表示取消成功。非法内容 400，会话过期 401，来源或防伪失败 403，非本人或不存在 404。服务异常或回执丢失只 GET 原任务，不能推定已停止。

| 锁内状态 | 取消与账目 |
| --- | --- |
| QUEUED | 关闭事件，不创建尝试，不占额度 |
| CLAIMED | 尝试 UNSENT / RELEASED，原预留一次归还 |
| SENDING | 不断流，可能计费，按原响应或未决证据结算 |
| 终态 | 复用原结果，不解冻、不复活 |

取消只影响单项，不能释放已绑定的计划位置供重绑。传输原因 CANCELLED 可能发生在写出后，不能替代任务状态。

## 单实例故障恢复与未决费用

1. 先在原入口暂停新受理（本机直连时协调所有调用方停提，未提供管理开关），停止 [XXL-Job 周期任务](../deploy/middleware/README.md#可选的单实例任务补偿)。确认库、队列、应用版本与时区一致，记录非敏感任务号。检查下列汇总，正常运行的实例先等在途结束，再正常停机，留足原 40 秒收尾期。观察消费组未确认消息和发布租约，未排空时不要强杀或起第二个消费者。
2. 原实例异常退出时确认进程及端口已释放，保留 V003 数据、消息和原版本。仅启动一个兼容实例，核对启动恢复、队列和本地每秒扫描后再开放入口。数据库核查失败保持关闭，先恢复存储。未提交意图的失权项 NEED_AUTH，原预留释放。已提交意图但缺少可信终态的记 UNKNOWN / HELD。重复消息只确认已核实的终态。授权、会话与订阅不重建，不能凭任务号跨会话认领。重新测评需要新授权和确认，未决时先查账。
3. 使用授权的只读 MySQL 客户端。以下第一组定位残留，第二组在同一快照只查原任务及同计划明细。流式终态只有一条 terminal。时间戳按客户端时区显示，计划时间为 Unix 微秒。计数 sends 属于消息投递，intent_at 为发送意图，均无法证明实际上游次数。

```sql
SELECT state,COUNT(*) FROM evaluation_task GROUP BY state;
SELECT state,COUNT(*),MIN(due_at) FROM evaluation_outbox WHERE state<>'CLOSED' GROUP BY state;
SELECT quota,COUNT(*) FROM evaluation_attempt GROUP BY quota;
SELECT stage,COUNT(*) FROM evaluation_budget_task GROUP BY stage;

START TRANSACTION READ ONLY;
SET @task = '替换为任务号';
SELECT t.task_id,t.created_at,t.updated_at,t.state,a.phase,a.intent_at,a.finished_at,
       a.outcome,a.reason,a.http_status,a.quota,a.prompt_tokens,a.completion_tokens,a.total_tokens,
       o.state AS event_state,o.sends,o.due_at,o.lease_token IS NOT NULL AS leased,o.last_error,
       m.summary->'$.firstByteNs',m.summary->'$.firstTextNs',m.summary->'$.endNs',
       m.summary->'$.characterReason',m.summary->'$.tokenReason',
       d.budget_id,d.stage,d.reservation,d.settled,d.input_source,d.output_source
FROM evaluation_task t LEFT JOIN evaluation_attempt a USING(task_id)
LEFT JOIN evaluation_outbox o USING(task_id) LEFT JOIN evaluation_measurement m USING(task_id)
LEFT JOIN evaluation_budget_task d USING(task_id) WHERE t.task_id=@task;
SELECT seq,kind,elapsed_ns FROM evaluation_progress WHERE task_id=@task ORDER BY seq;
SELECT b.budget_id,b.created_us,b.deadline_us,b.parallelism,b.ledger,
       b.cells->'$[*].group',b.cells->'$[*].side',b.cells->'$[*].input',b.cells->'$[*].output',b.cells->'$[*].quote',
       d.task_id,d.group_no,d.side,d.slot_no,d.current_flag,d.stage,d.blocked_reason,
       d.reservation,d.settled,d.input_source,d.output_source
FROM evaluation_budget_task original JOIN evaluation_budget b USING(budget_id)
JOIN evaluation_budget_task d ON d.budget_id=b.budget_id
WHERE original.task_id=@task ORDER BY d.group_no,d.side,d.slot_no,d.task_id;
COMMIT;
```

4. 按组、端、请求位和 current_flag 核对绑定，保留历史行。每个维度分别从 limits 减 used、reserved 和 frozen，按币种分列，负余额记录超额。按明细核对 RESERVED 的 reservation、USED 与 HELD 的 settled 分别等于对应汇总。释放和阻断不计入占用，旧 reservation 只是历史。并发看 parallelism 和当前执行位，时长看 deadline_us，不能将冻结算作在途并发或自动解冻。未配置币种上限不推算余额。
5. DECLARED 是上游声明，ESTIMATE 取对应输入输出计划值。按同一 cells 数组下标对齐组与端，核对报价模式、币种、单次或每百万 Token 价格。独立任务没有计划行，只核对自身尝试与单次占用。结算缺证保留未知，未拿到账单不能推断实扣。重复只读查询比对差异，不导出身份、密钥、完整地址、提示词或正文。缺少关联证据或汇总不符时暂停受影响受理，保留脱敏任务号、时间、状态和差异，不改表、不重放。
6. 核实消费与回调、原事件关闭、预留和冻结后再恢复调度及受理。回退仅用可识别 CANCELLED、V003 和现有账目的版本，否则保持关闭并修复兼容性。禁止用旧快照覆盖新账。

隔离集成套件中的 TaskCrashTest 在父进程保留合成 HTTPS 计数，子 JVM 只用隔离库和队列，屏障触发后以 72 退出。核对 BARRIER、CRASH、RECOVER 和最后 DRAIN、AGAIN 两轮计数。测试不可连接日常实例。
