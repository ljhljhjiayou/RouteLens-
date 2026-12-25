# RouteLens 本地中间件

从仓库根目录进入 `deploy/middleware`，以下命令在该目录的 PowerShell 中运行。依赖 Docker Desktop（WSL 2、Linux amd64）、Node 24、Java 21、Maven 3.9.4。验证工具使用独立 POM，不参与后端构建。

## 版本与来源

实测 Docker Engine 29.10.2、Compose v5.8.1（使用 docker compose 子命令）。清单按 Docker Hub 摘要锁定 MySQL 8.4.13、Redis 7.4.12、apache/rocketmq 5.3.4、xuxueli/xxl-job-admin 3.1.1 和 eclipse-temurin 21 JRE。Maven 构建使用 RocketMQ Java 客户端 5.2.2 和 XXL-Job Core 3.1.1。

[调度表来源](https://github.com/xuxueli/xxl-job/blob/3.1.1/doc/db/tables_xxl_job.sql)为 Admin 同一版本。原始 SQL SHA-256 为 `07B568CAC6AC7C20FB6558B45AFFB762016682957E7B9AF2A4ED410BAC0C5452`。仅使用建表部分，跳过示例数据。下载文件放在忽略目录 .local，构建产物放在 target。

## 在 PowerShell 准备

1. 首次运行 `node ctl.mjs init` 创建本地 .env。每项凭据独立随机生成，不提交或分享该文件。已有文件不会被覆盖。通过 .env 调整四个端口，默认仅绑定 127.0.0.1 的 13306、16379、18081、18082。保留原密码与对应数据卷。
2. `node ctl.mjs prepare` 下载并校验 SQL，随后 `mvn clean package` 编译独立工具。切换版本时清理旧构建，下载失败时检查 GitHub 和 Maven 仓库连接。
3. `node ctl.mjs preflight` 检查参数、Compose 解析及端口。项目名可作为第二个参数，例如 `node ctl.mjs preflight rltest`。同一轮始终使用同一项目名，默认 routelens。并行项目需要不同端口，建议逐个运行。
4. 按需提前执行 `docker compose --profile "*" pull`。禁止输出包含凭据的完整 compose config。避免直接启动全部 profile，使用下述入口保障初始化顺序。

## 启停与存储

- `node ctl.mjs up` 在 180 秒内按序启动依赖，初始化库和消息资源后启动 Admin。重复启动前先 stop，已启动时用 `node ctl.mjs ready` 复核。config 为 20 秒，独立存储检查各 30 秒，路由 45 秒，Admin 登录 30 秒。失败退出非零，后续阶段显示 SKIPPED。先检查 Docker Desktop、端口和项目名，再按服务查看状态，勿分享原始日志。
- `node ctl.mjs storage` 会初始化空库并复查。已存在部分表或版本不符时先备份并人工修复，避免重放 SQL。app 只读写 routelens，scheduler 只读写 xxl_job，probe 仅能操作 rl_verify 标记并读取限定视图。Redis 未认证应返回 NOAUTH，检查 .env 和容器配置是否一致，验证键 60 秒过期，读回即删。
- `node ctl.mjs keep routelens` 输出标记，重启后用 `node ctl.mjs read routelens <标记>` 核对，`node ctl.mjs remove routelens <标记>` 仅删除该条。
- `node ctl.mjs stop` 在 90 秒内移除该项目的容器与网络，保留 database 和 messages 命名卷。销毁数据是单独操作，先备份，核对 `docker volume ls --filter label=com.docker.compose.project=routelens`，仅在明确确认后使用 `docker volume rm routelens_database routelens_messages`。其他项目名须逐项替换，禁止全局清理。

## 消息验证

`node ctl.mjs routes` 确认 18081、路由与组，缺失时创建 RL_CHECK 和 RL_CHECK_GROUP，已有条目不重置。仅限本地专用队列。同一项目串行执行 `node ctl.mjs mq`，30 秒内应打印同一运行标识的 SENT 和 ACK。消息体只含 32 位随机标识和版本 1。stale 为旧消息数，duplicates 为同批多余匹配数。使用 `node ctl.mjs pause` 暂停本轮接收，应在发送后超时失败，再运行 mq，旧消息不能抵作本次成功。

## 一次调度与完整验收

1. up 成功后，用 admin 和本地 .env 的 ADMIN_PASSWORD 登录 http://127.0.0.1:18082/xxl-job-admin/ 。不要把密码贴到命令行。仅供本机开发，沿用该版本的登录存储格式，不用于生产。
2. 首次在「执行器管理 → 新增」填 AppName `rl-check`、名称 RouteLens、自动注册。再到「任务管理 → 新增」选择这个执行器，描述 RouteLens check，负责人 RouteLens，调度类型无，运行模式 BEAN，JobHandler 为 `rlNoop`，失败重试 0，子任务和参数留空，保存后维持 STOP。后续复用这唯一一组和一项任务，禁止开启周期调度。
3. `node ctl.mjs check` 依次验证就绪、消息和调度。单独复核调度可用 `node ctl.mjs dispatch`。工具拉起专用执行器，最多等 90 秒。看到 Trigger 提示后，180 秒内在对应任务的「操作」下拉菜单点一次「执行一次」，把本次 32 位标识原样粘贴到执行参数，机器地址留空，保存一次。不要点击启动或再次提交。
4. 调度日志的触发和执行都应成功。工具持续观察 60 秒，另留 5 秒用于读取结果，核对标识、记录 ID、唯一执行、回调和停用状态，然后停止执行器。该处理器仅校验参数和记录结果，容器只接收通信令牌，无应用凭据，使用内部网络。框架会留下调度记录。
5. 缺少执行器时核对 Admin 与执行器的令牌一致、容器名互通、唯一注册地址为 http://executor:9999/。登录失败时检查 .env 与已有卷是否匹配。使用 `node --test verdict.test.mjs` 复核回调缺失、重复与失败判定。

## 本机资源与排障

Docker Desktop 的 Linux 环境本次可用约 7.56 GiB。五个常驻容器采样合计约 1.25 GiB，验证客户端采样约 96 MiB，执行器约 53 MiB。采样不代表峰值，未包含 Docker Desktop、WSL 和宿主开发工具。建议先保留本机默认资源设置，用 `docker stats --no-stream` 观察，开发结束后按需停止。初次拉取耗时取决于网络。

本地网络为两个桥接网络。验证工具和 NameServer 只连内部网络，四个发布入口另外接入 local 网络供宿主机回环访问。请勿将管理台、数据库或消息代理公开部署。若初次启动失败，先查看 `docker compose --profile "*" ps -a`，确认数据库版本、凭据和路由，修复后 stop 再 up。先停止应用再验收独立启动，切勿直接删除卷来处理启动失败。

## V0.2 任务资源

在本目录完成 up 和 ready 后执行 `node ctl.mjs tasks $project`。仅迁移步骤通过容器本地管理员执行 migrations/V001__evaluation.sql、migrations/V002__streaming.sql 和 migrations/V003__budget.sql，业务端沿用 app，不授予建表权限。新库与现有卷都可重复执行，先备份已有业务数据。若版本或结构不符请停止并检查迁移历史，不删除数据卷。独立创建 RL_EVALUATION_TASK 和 RL_EVALUATION_TASK_GROUP，不替换 RL_CHECK。以 `node ctl.mjs mq $project` 复查原探针。宿主机访问 Proxy 应使用 MQ_PORT，不能使用容器服务名。

升级前停止受理并排空在途任务，备份业务库。V002 保留测量和进度，V003 增加 evaluation_budget、evaluation_budget_task、evaluation_budget_addition。启动要求完整版本 1、2、3 和 app 的查询、插入、更新权限，沿用 routelens 库授权。升级前在隔离库验证从空库和旧备份升级、重复执行 tasks 及历史查询。旧包只识别 1、2。仅在切换前无新业务写入时可恢复已核验的旧备份再启旧包，否则停止受理、保留新库并使用兼容修复版本。禁止删除版本登记或重放任务。

宿主机业务消费要求独立 Proxy 使用 CLUSTER 模式及请求端口。升级内嵌 Proxy 部署时，先用原项目名 stop 再 up，保留 .env 与原卷。容器探针访问 proxy:8081，宿主机访问 127.0.0.1 的 MQ_PORT。TCP 可达但客户端超时时检查是否仍在使用内嵌 Proxy 并返回容器 IP。独立 Proxy 增加一个 JVM，请用 docker stats 评估本机资源。

## 可选的单实例任务补偿

默认不启用。用原 Admin 与 JOB_TOKEN，只有内部网络的 recovery 执行器处理 rlReconcile。它不映射端口、不接触业务库或模型密钥。保持 rl-check / rlNoop 独立且停止周期调度。不要给非可信人员 Admin 或共享目录写权限。

1. 在独立项目完成上面的 up、tasks 和工具构建。在本目录建专用空目录 `.local/recovery`，禁止链接与公共写入，仅授予本机应用账户和容器 UID 10001 所需读写权限。Docker Desktop 需允许绑定和同目录原子重命名。不要挂载整个 .local。
2. `docker compose -p $project up -d --no-deps recovery`。应用启动前将 RL_TASK_RECOVERY_DIR 设为此目录绝对路径，只启一个消费者。未设置时仅启动恢复与每秒本地核查。Admin 注册自动地址执行器 rl-recovery，确认 http://recovery:9999/，建空参数 BEAN 任务 rlReconcile，FIRST、丢弃后续调度、错过不补、重试 0、无子任务。先停止状态手动触发，再在隔离环境验证固定间隔 15 秒。
3. 对照 Admin 日志号，trigger/handle 200 和 published 仅说明发布标记，merged 表示已有待处理标记。核对应用 Recovery 同号 scan complete，再查原事件 sends、due_at 和状态。无扫描记录先看注册、鉴权、参数、目录两侧权限、pending 和应用日志。失败按原本地扫描恢复，不改表、不手工重投。不要把扫描成功当作模型或消息成功。
4. 可在隔离库单独运行 TaskDatabaseTest#recoverySignal，将 RL_TEST_SIGNAL_DIR 设为同一空目录，按 AWAIT SIGNAL 1 手动触发，第二次提示后启动周期，见 SIGNAL SENT 2 立即停用并确认 trigger_status=0。该测试保留原数据库和发布逻辑，队列发送使用测试替身，暂停常规定时及提交唤醒以区分来源。清除测试变量后运行常规集成套件。应用未运行时连续触发验证标记合并，勿删除仍在使用的标记。
5. 先停周期并确认无新触发，再 `docker compose -p $project stop recovery`，清除 RL_TASK_RECOVERY_DIR，按后端恢复手册安全重启。回调错误不应阻止原本地扫描。
