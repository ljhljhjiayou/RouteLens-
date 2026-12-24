# V0.2 单次线路测评演示

## 从前端首页进入

在 frontend 目录完成 npm ci 后运行 npm run dev，打开终端显示的[首页](http://localhost:5173/)，点击“开始单次测评”。免费演示连接下文的 18084 服务，真实测评连接[真实后端](../backend/README.md)的 8080 服务。仅需一种模式时只启动对应服务。切换不会取消任务，回到原模式可查看进度。

同时运行时，为演示使用独立工作副本中的 deploy/middleware 与独立项目名 rlform24，在该副本的 .env 设置 MYSQL_PORT=23306、MQ_PORT=28081、REDIS_PORT=26379、ADMIN_PORT=28082。按下文在演示副本启动中间件和测试后端，真实服务保留原端口与独立项目名。严禁共用数据库、队列和数据卷。只需启动一个前端。

## 准备独立环境

演示只连接本机 HTTPS 夹具。使用 Java 21、Maven、Node 24、npm 11 和 Docker Desktop。在仓库根目录打开 PowerShell，先按[中间件指南](../deploy/middleware/README.md)完成 .env、prepare 与工具构建。检查 Docker 磁盘和端口，确认没有日常开发实例使用同一组端口。使用独立 Compose 项目，禁止连接共享库和队列。若另有项目在占用端口，请先处理占用。

```powershell
$project = 'rlform24'
node deploy/middleware/ctl.mjs up $project
node deploy/middleware/ctl.mjs tasks $project
node deploy/middleware/ctl.mjs ready $project
```

逐条确认成功。首次启动若 Proxy 比 Broker 路由更早就绪且日志明确提示 DefaultHeartBeatSyncerTopic 创建失败，待 Broker 就绪后用同项目名 stop、up 重试，保留数据卷。其他错误先查日志与端口，不要放开公网地址校验。

## 运行

在仓库根目录的专用终端只传入所需测试配置。启动器固定监听 127.0.0.1:18084，无需静态页面。测试类路径使用临时证书和仅解析模拟域名的回环解析器，真实服务包没有此启动器。同一中间件项目不得同时运行其他任务消费者或集成测试。

```powershell
foreach ($line in Get-Content deploy/middleware/.env) {
    if ($line -match '^APP_PASSWORD=(.+)$') { $env:RL_TASK_DB_PASSWORD = $Matches[1] }
    if ($line -match '^MYSQL_PORT=(\d+)$') { $env:RL_TASK_DB_PORT = $Matches[1] }
    if ($line -match '^MQ_PORT=(\d+)$') { $env:RL_TASK_MQ_PORT = $Matches[1] }
}
$env:RL_TASK_IT = 'true'
mvn -f backend/pom.xml test "-Dtest=EvaluationDemo" "-Dsurefire.failIfNoSpecifiedTests=false"
```

等待 DEMO READY，从前端进入[免费演示](http://localhost:5173/evaluate/demo)。若页面显示真实线路或要求密钥，立即停止，检查地址和启动器。仅在“模拟演示”模式复测。若提示服务不可用，确认浏览器允许会话存储，检查前端终端地址与演示端口。若需使用原后端直连入口，先在 frontend 执行 npm run build，并在启动演示前将 RL_EVALUATION_DIST 设置为 frontend/dist 的绝对路径。

## 四例操作

每次选择一项、勾选确认、点击“运行免费演示”。结束后点“开始新测评”。终端对应场景的 calls 计数每次只应增加 1。不要复制请求头、Cookie、凭证或网络原始文件。

| 场景 | 页面和数据库应当一致 |
| --- | --- |
| 正常响应 | 先出现首字节，立即刷新，恢复同一任务后完成。TTFB 约 100 ms，TTFT 约 800 ms，字符速度约 10，SUCCEEDED / OK / USED |
| 完整结束 · 无有效正文 | 无有效正文，FAILED_RECEIVED / NO_VISIBLE_TEXT / USED，无 TTFT |
| 空响应 · 零字节 | 空响应，结果待核实，UNKNOWN / EMPTY_BODY / HELD，无 TTFT |
| 输出中断 | 输出中断，结果待核实，UNKNOWN / INCOMPLETE_STREAM / HELD，有首文本时间 |

真实套接字受调度影响，精确时间用可控时钟单测核对。后三例无速度。刷新断开的是进度订阅，任务仍会执行。若尚未收到受理回执，等几秒点击查询原任务，切勿重复提交。用第二个独立浏览器上下文确认不能读取他人任务。

## 数据核对与停止

在独立测试库通过受控 SQL 客户端执行以下只读查询。按页面任务号核对，终态每项仅一条。上游次数来自模拟服务器计数，不能仅凭消息条数推断。

```sql
SELECT t.task_id,t.state,a.reason,a.quota,
       m.summary->>'$.firstByteNs' AS first_byte_ns,
       m.summary->>'$.firstTextNs' AS first_text_ns,
       m.summary->>'$.charactersPerSecond' AS cps,
       m.summary->>'$.estimatedTokensPerSecond' AS tps,
       (SELECT COUNT(*) FROM evaluation_progress p
          WHERE p.task_id=t.task_id AND p.kind='terminal') AS finals
FROM evaluation_task t JOIN evaluation_attempt a USING(task_id)
JOIN evaluation_measurement m USING(task_id)
ORDER BY t.created_at DESC LIMIT 4;
```

演示最多运行 30 分钟。待任务结束后，在仓库根目录另一个终端执行下列第一条，等启动器正常退出后再执行第二条。若上次强制停止留下标记文件，先确认没有演示进程，再移除该标记。关闭专用终端清理环境变量。保留独立测试卷。

```powershell
New-Item -ItemType File backend/routelens-bootstrap/target/stop-demo
node deploy/middleware/ctl.mjs stop rlform24
```

## 本机验收记录

2026-12-23，另从 localhost:5173 首页在 360 px 宽度进入模式选择，四例各触发一次本地模拟上游。正常场景在首字节后刷新恢复，切至真实表单再切回恢复中断报告，两种模式的 Cookie 路径独立。浏览器拦截真实提交，未测商业线路。

2026-12-23，隔离项目 rlform24。Chrome 独立上下文使用真实页面、MySQL、RocketMQ、回环 HTTPS 模拟上游和 SSE。正常流在首字节出现后刷新，沿用原任务恢复，终态前已显示首字节。浏览器检查了 1160 px 与 360 px 布局、键盘确认、终态标题焦点和跨身份拒绝。下列时间来自同一轮浏览器验收，包含本机调度开销，不可用于推断商业线路质量。

| 路径 | TTFB | 文本 TTFT | 速度 | 已用 / 待核实 | 模拟上游增量 |
| --- | --- | --- | --- | --- | --- |
| 正常 | 104.7 ms | 806.2 ms | 9.77 字符/秒，6.07 估算 Token/秒 | 1 / 0 | 1 |
| 无正文但完整结束 | 115.8 ms | — | — | 1 / 0 | 1 |
| 零字节 | 112.2 ms | — | — | 0 / 1 | 1 |
| 输出中断 | 102.9 ms | 805.8 ms | — | 0 / 1 | 1 |

正常流相对 100/800 ms 基准的偏差为 +4.7/+6.2 ms。四例的原因、额度和时间均与数据库一致，各只有一个终态。额外一次模拟提交丢失回执，同键重放返回同一任务，同键改场景返回 409，页面仅按键查单并恢复，模拟上游只增加一次。演示夹带密钥返回 400，未增加调用。浏览器未发现凭证进入 URL、页面内容、控制台或存储，后端日志未命中合成敏感标记。数据库与浏览器创建时间已按同一时刻核对。

首次全新建卷时 Proxy 曾因系统主题尚未可用而退出，待 Broker 就绪后恢复。保留卷按上述顺序完整停启并复测通过。

回归覆盖前端 29 项测试与生产构建、后端默认构建（73 项执行，18 项按条件跳过）、启用 RL_TASK_IT 后的 97 项测试（无跳过）及直连和 Vite 健康代理。测试 JVM 预加载 Mockito 5.17.0，日志写入构建目录。StreamingFlow 核对队列消息仅有任务号与版本、无自定义属性，使用合成密钥、订阅凭证、提示词和回答标记核查数据库、SSE 与报告。扫描 16 份测试输出、演示和客户端日志，未检出测试敏感标记或未捕获异常。全程没有向商业模型发送请求。

## 3.3 开发验收专用双端环境

用户免费演示仍只有原四个场景。计划测试启动器位于测试源码，仅在独立测试环境运行。按上文准备独立中间件和测试环境变量（含 RL_TASK_IT），使用空闲的 18083、19131、19132 端口。与 EvaluationDemo 或集成测试使用同一隔离库和队列时必须先停止前一个进程，禁止同时消费。若需同时打开前端两种模式，分别使用独立的中间件项目和端口。

从仓库根目录执行。先在 frontend 运行 npm run build，以下启动器同时支持后端直连静态页。

```powershell
$env:RL_EVALUATION_DIST=(Resolve-Path frontend/dist).Path
$env:RL_TEST_A='ok'
$env:RL_TEST_B='missing'
mvn -f backend/pom.xml test "-Dtest=PlanningLauncher" "-Dsurefire.failIfNoSpecifiedTests=false" "-DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.17.0/mockito-core-5.17.0.jar"
```

等待 PLANNING READY。访问 http://127.0.0.1:18083/evaluate 或在 frontend 的新终端设置 `$env:RL_LIVE_PORT='18083'` 后运行 `npm run dev -- --host 127.0.0.1`，从 /evaluate/live 进入计划区。确认是测试启动器，禁止输入商业密钥。只允许两个根地址 https://a.relay.example:19131/tenant/v1 和 https://b.relay.example:19132/tenant/v1，合成测试值为 `fixture-only`。

1. 直接手填并预览，控制台无 FIXTURE 请求。改为双端，A 选 Responses、B 选 Messages，分别授权查询。A 返回五项，B 返回 404。两端各一次 GET，POST 为零。查询后密钥框清空。
2. 搜索 Foo 并保留两种大小写别名，补足 A 五行，B 手填五个不同别名。第一组 A 按次 0.02 USD，B 每百万输入 2、输出 8 USD，预计 1000 和 200 Token。验证首组 0.0236 USD、全计划十次、八项未知。重排、改价、预览、刷新均不应增加调用次数。检查会话存储无草稿及密钥，切模式不提交任务。
3. 回到单次测评，使用 A 测试地址、合成值与任意测试模型，确认后立即切换计划，再返回查看报告。只应新增一次 POST。仅保留端别、方法、计数和断言结果，禁止导出带请求体的网络记录。
4. 从根目录用 `New-Item -ItemType File backend/routelens-bootstrap/target/stop-planning` 正常退出。修改 RL_TEST_A 或 RL_TEST_B 后重新启动可选 ok、missing、auth、slow、partial、echo，分别覆盖正常、无目录、认证、超时、部分与回显。仅启动器读取场景，无浏览器控制接口。每次启动重置计数。关闭本轮前端及独立中间件，勿删除用户数据。

## 3.4 隔离并发验收

按上文准备隔离数据库、RocketMQ 与前端构建。一次只启动一个隔离消费者。运行 PlanningLauncher 前设置 `RL_TEST_HOLD=true`、`RL_TEST_B=ok`，用 18083 的 /evaluate 或指向该端口的 Vite /evaluate/live。只使用夹具地址和合成凭据，示例模型为 original。负载开关仅在测试启动器生效。

1. 创建空文件 `backend/routelens-bootstrap/target/hold-planning`，使模拟推理等待，8 秒自动放行。用同一浏览器会话并发提交 6 个不同意图，再用表单确认第 7 项。应显示未受理，保留地址和模型、清除密钥与勾选，无待查询意图。删除标记并等前 6 项完成。
2. 再设标记，先提交两项，表单重新确认第 3 项。用浏览器测试拦截器在后端返回 202 后丢弃这次回执。页面只按原键查询，显示等待。刷新后只按原任务号查询。会话存储只含 key、taskId、cursor。移除标记后核对每条路径共 9 次 POST 到模拟上游。
3. 双向隔离用独立会话向 A、B 各填满 2 个运行和 8 个等待位置，在屏障解除前检查健康、本人快照、两次订阅、无密钥预览和目录查询。反向阻塞 8 个目录请求时仍应有 4 个推理请求重叠。后端 ConcurrencyLoadTest 留存各轮汇总和排空证据。
4. 清理标记并停止 PlanningLauncher，再启动 EvaluationDemo 回归四场景。禁止将测试流量发送到日常使用的服务。

### 深度和预算试算

使用迁移到 V003 的隔离环境，分别从直连 /evaluate 与 Vite 真实模式进入计划区。手填模型，不填密钥。切换快速、标准、深度、自定义，按每端每模型核对 5、20、60、1–60 位。填总次数、输入与输出 Token、时长秒数和并发，按需启用分币种上限。按后端 README 的双端示例复算缺口，移除一端报价，检查未知位和不可提交提示。切回原预览、刷新并核查旧结果失效和草稿清空。只应发送预览请求，核查预算表、任务表和夹具计数不变。免费演示仍只验证原四场景。
