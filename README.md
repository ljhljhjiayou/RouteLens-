# RouteLens 本地开发指南

V0.1 用宿主机启动 Java 和 Vue，用 Docker Desktop 运行四项中间件。验收包含中间件就绪、后端直连、浏览器同源转发三部分。后端尚未接入业务存储或队列，不需要模型密钥。

## 工作区与配置

打开三个 PowerShell 终端，均从仓库根目录开始。A 管理中间件及复查，B 运行[后端](backend/README.md)，C 运行[前端](frontend/README.md)。每个命令单独执行，退出码非零时先排障，不继续判定成功。

- 检查 `mvn -version` 使用 Java 21 和 Maven 3.9.4+，`java -version` 同为 21，`node -v` 为 24，`npm -v` 为 11。确认 `curl.exe` 可用、`docker version` 显示 Linux 引擎、`docker compose version` 可运行，准备 Chrome 或 Edge。
- 首次需可访问 Maven、npm、GitHub 和 Docker Hub。冷启动用独立检出，无 .env、target、node_modules、dist、.local 或本轮服务。允许复用下载缓存，注明命中情况。选择没有旧容器和卷的新项目名，勿清除原项目数据。

| 配置 | 默认或生成方式 | 归属和生效规则 |
| --- | --- | --- |
| SERVER_PORT | 8080 | B 的 Spring Boot、C 的代理和 A 的检查共同使用。当前会话覆盖默认值 |
| RL_FRONTEND_PORT | 5173 | A、C 的联调专用端口，当前会话优先 |
| SERVER_ADDRESS | 联调固定 127.0.0.1 | 仅在 B 设置。前端代理和检查也固定使用该地址 |
| MYSQL_PORT、REDIS_PORT | 13306、16379 | 中间件 .env 控制宿主端口 |
| MQ_PORT、ADMIN_PORT | 18081、18082 | 同上，分别对应 Proxy 与调度中心 |
| MYSQL_ROOT_PASSWORD、APP_PASSWORD、PROBE_PASSWORD、JOB_DB_PASSWORD | init 在本机分别随机生成 | 初始化、应用、验证及调度数据库身份 |
| ADMIN_PASSWORD、JOB_TOKEN、REDIS_PASSWORD | 同上 | 调度登录、执行器通信、缓存认证 |

端口用互异的十进制整数 1024–65535，不允许空值。默认无需设置应用端口。要改端口，在 A、B、C **分别**执行以下两行，重启相关应用。各窗口不会同步变量。仅使用 127.0.0.1，localhost 可能指向另一 IPv6 进程。

```powershell
$env:SERVER_PORT = '18080'
$env:RL_FRONTEND_PORT = '5174'
```

中间件配置仅存于 [deploy/middleware](deploy/middleware/README.md) 的 .env，与命名卷配套保留。仅在该目录修改四个端口，先停后改再启动。不要把该文件导入应用会话、复制到前端、改为 VITE_ 变量或共享完整环境输出。

## 首次启动

### A · 准备和启动中间件

在根目录指定项目名（示例 rlfirst01，首次使用前核对 docker ps -a 和 docker volume ls）。日常复用原名称和配套 .env，跳过 init。已运行时跳过预检及 up，直接 ready。首次 setup 或版本变动时重新 prepare、构建和拉取。

```powershell
$project = 'rlfirst01'
cd deploy/middleware
node ctl.mjs init
node ctl.mjs prepare
mvn clean package
docker compose --profile "*" pull --policy missing
node ../../frontend/local/health.ts preflight
node ctl.mjs preflight $project
node ctl.mjs up $project
node ctl.mjs ready $project
```

镜像按清单中的摘要复用，仅拉取缺失项。若拉取报 EOF，先检查 Docker Hub 连通性再重试该步，不重复生成凭据。up 等待上限 180 秒。MySQL、Redis、RocketMQ、XXL-Job 必须全部 OK。ready 已足够验证依赖就绪。另测消息与手动调度见中间件说明中的 check。

### B · 构建并启动后端

```powershell
$env:SERVER_ADDRESS = '127.0.0.1'
mvn -f backend/pom.xml clean verify
java -jar backend/routelens-bootstrap/target/routelens-bootstrap-0.1.0-SNAPSHOT.jar
```

构建应为 SUCCESS。启动后 60 秒内确认本轮 Java 进程已监听，默认直连 http://127.0.0.1:8080/actuator/health 。

### C · 安装并启动前端

```powershell
cd frontend
npm ci
npm run test
npm run build
npm run dev:local
```

测试和构建通过后 30 秒内打开 http://127.0.0.1:5173/ 和 /admin。日常启动已安装且依赖未变时只需最后一条。独立开发仍使用 npm run dev。

## A · 联通检查与排障

从 deploy/middleware 复查依赖，然后检查本轮进程。将预期端口替换为本次值。核对地址为 127.0.0.1、PID 对应刚启动的 Java 和 Node，不能凭已有服务返回 200 认定启动成功。

```powershell
node ctl.mjs ready $project
Get-NetTCPConnection -State Listen -LocalAddress 127.0.0.1 -LocalPort 8080,5173 |
  Select-Object LocalPort,OwningProcess
Push-Location ../../frontend
npm run check:local
Pop-Location
```

检查工具分别报告 direct 和 proxy，每项最多 5 秒，任何一项失败都非零退出。浏览器打开前端首页，按 F12 打开 Network，切到 Console 主动执行下面这一行，再回 Network 检查请求。

```js
await fetch('/__local/health', {cache:'no-store'}).then(async r => [r.status, await r.text()])
```

请求必须发往前端来源，默认 http://127.0.0.1:5173/__local/health 。直连和同源均应为 HTTP 200，JSON 仅含 `{"status":"UP"}`。浏览器不会自动探活。**四项 ready、两项命令行检查和真实浏览器检查须在同一轮全部通过**，任一失败则该轮失败，未执行项标记为跳过。

| 现象 | 排查和复测 |
| --- | --- |
| 端口冲突 | 不结束原进程或自动换端口。核对监听者，更改本轮配置并重新预检 |
| 中间件失败 | 按组件查看项目状态及[排障说明](deploy/middleware/README.md)，恢复后重新 ready，不能以应用 UP 替代 |
| 首次 up 在 RocketMQ 阶段失败，Admin 被跳过 | 在 A 检查 `docker compose -p $project ps`。Broker 就绪后执行 `node ctl.mjs routes $project` 补查路由，确认成功再用同一项目名依次执行 stop、up、ready，不重新 init，不删卷 |
| direct 失败 | 核对 B 的启动结果、SERVER_PORT、地址和 PID |
| proxy 失败 | 核对 A、B、C 端口、dev:local 模式和路径。400 表示带查询，404 表示未知路径，405 表示方法错误，502 表示后端不可用或响应不符，504 表示代理等待超过 4 秒 |
| 页面可见但请求得到 HTML | 检查是否用了普通 dev、预览服务或错误地址，页面回退不算通过 |

做恢复演练时保持 C 运行，停止 B，再次请求应失败，页面和导航仍可用。重启 B 后用新请求验证恢复。换端口后重复验收。记录检出版本、工具版本、缓存情况、项目名、端口与 PID、各阶段耗时及退出码、浏览器路径与状态、故障恢复和清理结果。用 docker stats --no-stream 和 Get-Process -Id 对照同一时段容器 CPU、内存与应用工作集。只记必要字段，不提交完整 HAR、凭据、命令行或环境转储。

## 停机与恢复设置

在 C、B 依次按 Ctrl+C 停止本轮进程，在 A 的 deploy/middleware 运行 `node ctl.mjs stop $project`。检查本轮端口释放、项目卷保留。关闭本轮新终端即可清除会话覆盖；复用旧终端时恢复原值，原本不存在的变量可用 `Remove-Item Env:SERVER_PORT,Env:SERVER_ADDRESS,Env:RL_FRONTEND_PORT -ErrorAction SilentlyContinue` 清除。勿结束其他项目的进程或删除已有卷。
