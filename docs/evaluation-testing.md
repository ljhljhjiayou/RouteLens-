# 测评工作台开发验收

仅供开发者在隔离环境复现，记录和截图须标注“模拟验收”。测试与真实服务复用相同表单，页面费用提示和 live 会话标识不能证明实际扣费。使用独立浏览器上下文，核对启动器、端口和代理目标，禁止输入商业密钥。

## 准备独立环境

测试只连接本机 HTTPS 夹具。使用 Java 21、Maven、Node 24、npm 11 和 Docker Desktop。在仓库根目录打开 PowerShell，先按[中间件指南](../deploy/middleware/README.md)完成 .env、prepare 与工具构建。检查 Docker 磁盘和端口，确认没有日常开发实例使用同一组端口。使用独立 Compose 项目，禁止连接共享库和队列。为独立工作副本的 .env 配置空闲的 MYSQL_PORT、REDIS_PORT、MQ_PORT 和 ADMIN_PORT。核对项目名与卷未使用。

```powershell
$project = 'rlcheck25'
node deploy/middleware/ctl.mjs preflight $project
node deploy/middleware/ctl.mjs up $project
node deploy/middleware/ctl.mjs tasks $project
node deploy/middleware/ctl.mjs ready $project
```

逐条确认成功。首次启动若 Proxy 比 Broker 路由更早就绪且日志明确提示 DefaultHeartBeatSyncerTopic 创建失败，待 Broker 就绪后用同项目名 stop、up 重试，保留数据卷。其他错误先查日志与端口，不要放开公网地址校验。

## 运行

在仓库根目录的专用终端只传入所需测试配置。先在 frontend 运行 npm run build。启动器监听 127.0.0.1:18083，模拟站点占用 19131、19132。仅测试类路径使用临时证书和回环解析器。禁止与其他消费者或集成测试同时使用同一库和队列。

```powershell
foreach ($line in Get-Content deploy/middleware/.env) {
    if ($line -match '^APP_PASSWORD=(.+)$') { $env:RL_TASK_DB_PASSWORD = $Matches[1] }
    if ($line -match '^MYSQL_PORT=(\d+)$') { $env:RL_TASK_DB_PORT = $Matches[1] }
    if ($line -match '^MQ_PORT=(\d+)$') { $env:RL_TASK_MQ_PORT = $Matches[1] }
}
$env:RL_TASK_IT = 'true'
$env:RL_EVALUATION_DIST=(Resolve-Path frontend/dist).Path
$env:RL_TEST_A='ok'
$env:RL_TEST_B='missing'
$env:RL_TEST_CHAT='success'
mvn -f backend/pom.xml test "-Dtest=PlanningLauncher" "-Dsurefire.failIfNoSpecifiedTests=false" "-DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.17.0/mockito-core-5.17.0.jar"
```

等待 PLANNING READY。访问 http://127.0.0.1:18083/evaluate 或在 frontend 的独立新终端设置 `$env:RL_LIVE_PORT='18083'` 后运行 `npm run dev -- --host 127.0.0.1 --port 15173 --strictPort`，打开 /evaluate。勿向前端导入中间件变量。

## 四例操作

两种入口分别用 https://a.relay.example:19131/tenant/v1 、模型 original 和合成值 `fixture-only`。核对提示词后勾选确认，一次提交只增加一条 FIXTURE a POST。按下文正常停止启动器再修改 RL_TEST_CHAT 并重跑 Maven 命令。默认 success，未知值启动失败。每次重启使用新浏览器上下文。success 场景收到首字节后刷新，四例终态均再刷新一次，核对任务号和调用计数不变。不得记录凭据或请求原文。

| 场景 | 页面和数据库应当一致 |
| --- | --- |
| success 正常响应 | 有首字节与首文本，刷新只恢复原任务，SUCCEEDED / OK / USED |
| empty 完整结束 · 无有效正文 | 无有效正文，FAILED_RECEIVED / NO_VISIBLE_TEXT / USED，无 TTFT |
| zero 空响应 · 零字节 | 空响应，结果待核实，UNKNOWN / EMPTY_BODY / HELD，无 TTFT |
| interrupted 输出中断 | 输出中断，结果待核实，UNKNOWN / INCOMPLETE_STREAM / HELD，有首文本时间 |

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

启动器最多运行 30 分钟。任务结束、消息确认后，在仓库根目录另一个终端执行以下命令，等待 Maven 正常退出。不要为清零而释放 HELD。切换场景时保留中间件。全部结束后关闭专用 Vite 和测试终端，用原项目名执行 `node deploy/middleware/ctl.mjs stop rlcheck25`，保留数据卷。

```powershell
New-Item -ItemType File backend/routelens-bootstrap/target/stop-planning
```

检查 /evaluate/demo 未找到且不初始化会话，开发服务器 /__rl/demo/api/evaluation/session 返回 404。有效测试会话携带原场景字段提交单次任务应返回 400，核查任务、发件箱、预算和调用均无增量。运行集成测试后先记录基线，在隔离库只读复查下列结果。重启前已排队但未发送的任务应转入 NEED_AUTH，不能贡献新的 POST。检查未关闭事件、未结算预留与预期 HELD 的来源，未决结果不重发。

```sql
SELECT state, COUNT(*) FROM evaluation_task GROUP BY state;
SELECT state, COUNT(*) FROM evaluation_outbox GROUP BY state;
SELECT quota, reason, COUNT(*) FROM evaluation_attempt GROUP BY quota, reason;
SELECT stage, COUNT(*) FROM evaluation_budget_task GROUP BY stage;
SELECT COUNT(*) FROM evaluation_budget;
```

## 双端目录与三协议

恢复 RL_TEST_CHAT=success，沿用上方启动步骤。B 根地址为 https://b.relay.example:19132/tenant/v1。三协议流式调用按[后端指南](../backend/README.md)在独立集成测试核对，浏览器仅能执行单次 Chat。

1. 直接手填并预览，控制台无 FIXTURE 请求。改为双端，A 选 Responses、B 选 Messages，分别授权查询。A 返回五项，B 返回 404。两端各一次 GET，POST 为零。查询后密钥框清空。
2. 搜索 Foo 并保留两种大小写别名，补足 A 五行，B 手填五个不同别名。第一组 A 按次 0.02 USD，B 每百万输入 2、输出 8 USD，预计 1000 和 200 Token。验证首组 0.0236 USD、全计划十次、八项未知。重排、改价、预览、刷新均不应增加调用次数。检查会话存储无草稿及密钥，切换表单不提交任务。
3. 回到单次测评，使用 A 测试地址、合成值与任意测试模型，确认后立即切换计划，再返回查看报告。只应新增一次 POST。仅保留端别、方法、计数和断言结果，禁止导出带请求体的网络记录。
4. 从根目录用 `New-Item -ItemType File backend/routelens-bootstrap/target/stop-planning` 正常退出。修改 RL_TEST_A 或 RL_TEST_B 后重新启动可选 ok、missing、auth、slow、partial、echo，分别覆盖正常、无目录、认证、超时、部分与回显。仅启动器读取场景，无浏览器控制接口。每次启动重置计数。关闭本轮前端及独立中间件，勿删除用户数据。

## 3.4 隔离并发验收

按上文准备隔离数据库、RocketMQ 与前端构建。一次只启动一个隔离消费者。运行 PlanningLauncher 前设置 `RL_TEST_HOLD=true`、`RL_TEST_B=ok`，用 18083 的 /evaluate 或指向该端口的 Vite /evaluate。只使用夹具地址和合成凭据，示例模型为 original。负载开关仅在测试启动器生效。

1. 创建空文件 `backend/routelens-bootstrap/target/hold-planning`，使模拟推理等待，8 秒自动放行。用同一浏览器会话并发提交 6 个不同意图，再用表单确认第 7 项。应显示未受理，保留地址和模型、清除密钥与勾选，无待查询意图。删除标记并等前 6 项完成。
2. 再设标记，先提交两项，表单重新确认第 3 项。用浏览器测试拦截器在后端返回 202 后丢弃这次回执。页面只按原键查询，显示等待。刷新后只按原任务号查询。会话存储只含 key、taskId、cursor。移除标记后核对每条路径共 9 次 POST 到模拟上游。
3. 双向隔离用独立会话向 A、B 各填满 2 个运行和 8 个等待位置，在屏障解除前检查健康、本人快照、两次订阅、无密钥预览和目录查询。反向阻塞 8 个目录请求时仍应有 4 个推理请求重叠。后端 ConcurrencyLoadTest 留存各轮汇总和排空证据。
4. 清理标记并停止 PlanningLauncher，关闭 RL_TEST_HOLD 后按上文回归四场景。禁止将测试流量发送到日常使用的服务。

### 深度和预算试算

使用迁移到 V003 的隔离环境，分别从直连 /evaluate 与 Vite /evaluate 进入计划区。手填模型，不填密钥。切换快速、标准、深度、自定义，按每端每模型核对 5、20、60、1–60 位。填总次数、输入与输出 Token、时长秒数和并发，按需启用分币种上限。按后端 README 的双端示例复算缺口，移除一端报价，检查未知位和不可提交提示。切回原预览、刷新并核查旧结果失效和草稿清空。只应发送预览请求，核查预算表、任务表和夹具计数不变。

## 后续示例报告

待 V0.7 的 7.3 正式报告组件完成后另立变更，向统一组件传入预置模拟数据，显著标注“示例报告 · 模拟数据”。验证无需密钥、不读取个人记录、不建任务、不调用上游或变动预算。当前无示例报告页面或数据。

### 取消与发送竞争

在隔离成功场景用两个合成请求暂占执行位，第三个从页面提交。跟踪中取消并刷新，应显示已取消，查该任务无尝试且上游计数不增加。拦截取消响应模拟回执丢失，应只查询原编号。另一次延迟取消请求直到收到 sending 再放行，页面应提示可能计费，保留最终用量，计数只增加一次。分别用独立 Vite 和托管页重复。放弃跟踪和关页均不发送取消请求。
