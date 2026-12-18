# Design — Java 21 模块化单体启动基线

## Context

[产品设计](../define-routelens-product/design.md) 确定 Maven 模块化单体、单 JVM、消息队列和定时调度。当前仅有规划和[预研](../../../docs/research/RouteLens-技术预研.md)，尚无 pom.xml、Java 源码、测试或既有包名。开发机实查 Temurin 21.0.11 和 Maven 3.9.4，Maven 也使用该 JDK。只核验过版本，尚未做构建或启动实验。

## Goals / Non-Goals

本次目标是让接手工程的人能按同一条命令完成全量构建，再用一个应用包验证 HTTP 健康响应。行为以 [backend-foundation](specs/backend-foundation/spec.md) 为准。

范围对应产品任务 1.1。任务 1.2–1.4 分别拥有 Vue 骨架、中间件编排及联调。V0.1 仍需验证 RocketMQ 消息往返与 XXL-Job 无副作用调度。当前不创建其客户端、控制台或占位连接，不配置业务数据源、登录、统一业务响应、测评策略、线程池管理和付费调用。

## Decisions

### 1. 一个聚合父工程，两个直接子模块

下表为拟建目录和坐标。采用建议命名 `io.routelens`、开发版本 `0.1.0-SNAPSHOT`，仅供内部构建，不代表持有该域名或计划发布到公共仓库。

| 计划位置 | Maven 产物 | 职责与依赖 |
|---|---|---|
| backend/pom.xml | routelens-parent，pom | 聚合并供子模块继承，集中管理 Java、编码、依赖及插件版本，不承载运行时依赖 |
| backend/routelens-common/ | 普通 jar | 纯 Java 共享类型边界，包 io.routelens.common，不依赖 Spring、启动或业务模块 |
| backend/routelens-bootstrap/ | 可执行 jar | 唯一入口 io.routelens.RouteLensApplication，依赖 common，装配 Web 与健康检查 |
| backend/README.md | 使用说明 | 构建、启动、端口、故障排查、预期输出与扩展规则 |

Maven 的聚合顺序由依赖关系确定。启动模块通过普通编译依赖引用同版本 common，禁止反向依赖。common 初始只需包说明和边界声明，不人为添加工具类或业务 DTO。验证最终包内存在 common 库，避免在 IDE 中能运行、复制单包后缺失依赖。

若一次性建立产品规划的所有模块，初始化验收将被大量空壳干扰。V0.2 随首个可运行测评引入线路、协议和任务模块，后续按业务拆出引擎、评分及报告。新模块由父工程聚合，启动入口负责装配，业务模块不得依赖 bootstrap，也不得经 common 间接引用其他领域。

### 2. 工具链和依赖治理

- 采用系统 Maven，验收基线 3.9.4、JDK 21、编译 release 21、UTF-8。父工程在 validate 阶段用 Enforcer 检查 Java 主版本 21 和 Maven 最低 3.9.4。避免使用本机绝对路径、IDE 编译选项或额外的本地 install 步骤。
- 依据产品规划的 Spring Boot 3 建议，以 3.5.16 作为**本地初始化兼容性候选**。父工程继承 Spring Boot starter parent，统一锁定依赖和插件，未托管的插件显式定版。仅 bootstrap 声明 Boot 打包插件并执行一次 repackage，common 保持普通库。首次构建须检查 effective POM、依赖树和打包内容。
- [Spring 官方公告](https://spring.io/blog/2026/06/25/spring-boot-3-5-16-available-now/) 已说明 3.5.16 是 3.5 系列最后一个开源维护版本。上线前须评估受维护版本及 RocketMQ、XXL-Job 客户端兼容性，记录升级或维护方案。此次不擅自切换产品建议的大版本。
- bootstrap 直接依赖 Web MVC、Actuator 和测试 starter，测试依赖限定 test。当前仅需入站健康 HTTP 服务。后续的 WebClient 出站流式调用可独立引入，避免现在同时装配两套 Web 栈。普通库不继承 starter。

### 3. 默认启动与健康语义

默认启动不读取模型凭据，不依赖外部业务服务。构建阶段允许下载 Maven 依赖。后续集成配置单独显式启用，不以忽略必需依赖故障来制造健康状态。默认 HTTP 端口 8080，环境变量 SERVER_PORT 可覆盖，同端口提供探活。端口占用应使该进程退出，验收须检查新进程退出码，避免把旧进程的健康响应当作成功。

复用 Actuator 的 health 端点，不另写业务控制器。仅开放 health，关闭发现页与组件详情，不对响应套用业务外层包装。健康接口只说明当前启动基线可响应，不证明数据库、队列、上游模型或整条测评链路可用。后续按部署模式另定依赖就绪规则。

### 4. 验收层次

| 检查 | 实施后验证方法 | 通过依据 |
|---|---|---|
| 构建 | 从仓库根目录执行 `mvn -f backend/pom.xml clean verify` | 三个工程均成功，测试数量非零，不依赖预先安装本项目模块 |
| 模块边界 | 查看 dependency:tree、effective-pom 及 jar tf 输出 | common 无 Spring 和反向依赖，唯一启动包的 BOOT-INF/lib 包含 common |
| HTTP 集成 | 测试使用随机端口真实发起 HTTP 请求 | 正常响应只有 status=UP，三个未开放管理接口均为 404 |
| 产物冒烟 | 仅复制 bootstrap/target 下的可执行包至空目录，用 Java 21 启动 | 默认与覆盖端口分别通过健康检查，退出后端口释放 |
| 负向验证 | 分别使用 JDK 17、占用指定端口 | 前者在编译前失败，后者进程非零退出，原因可定位 |

## Risks / Trade-offs

- 新旧模块误继承运行依赖 → 父 POM 管理版本，具体依赖下沉，构建检查依赖树。
- 旧框架线后续维护成本 → 保留单点版本管理，联调前记录客户端兼容性，上线前复核维护状态。
- 轻量启动掩盖全栈资源压力 → 任务 1.3–1.4 单独记录消息、调度和数据库同时运行的资源基线，不能以空应用启动替代。

## Migration Plan

无旧数据或运行中服务需要迁移。实现阶段先验证 Maven 构建图，再接入唯一启动入口和自动化探活。仅在构建、单包启动与负向验收都有证据后，才将产品任务 1.1 视为完成。回退以该独立实现变更为单位，不改动产品规划或其他任务的工程文件。
