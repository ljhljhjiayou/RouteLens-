# Tasks — 产品路线 V0.1 / 1.1

仅跟踪 [后端基础规范](specs/backend-foundation/spec.md) 的后续实现。[设计](design.md) 中的模块命名与版本为本变更建议，任务完成需有实际验证记录。

## 1. 父工程和构建边界

- [x] 1.1 建立 backend/pom.xml、routelens-common 与 routelens-bootstrap 两个子 POM，执行 `mvn -f backend/pom.xml validate` 确认三个工程进入同一构建。
- [x] 1.2 集中配置 UTF-8、Java 21、版本管理和工具链检查，通过 effective-pom 核对生效值，验证 JDK 21 可通过而 JDK 17 在编译前失败。
- [x] 1.3 定义 common 包边界和 bootstrap 到 common 的单向依赖，检查 dependency:tree，确保普通库无 Spring 依赖、无反向边。
- [x] 1.4 在 backend/README.md 记录模块职责、版本选择与维护风险，核对相对路径和实际 JVM、Maven 版本。

## 2. 启动与打包

- [x] 2.1 仅在 bootstrap 添加启动入口、Web 和 Actuator 依赖与打包插件，执行 package 并检查仅该模块生成可执行应用包，包内含 common。
- [x] 2.2 设置独立启动、默认端口、运行时端口覆盖及最小管理端点，确认无凭据和外部服务时应用上下文测试通过。
- [x] 2.3 增加随机端口 HTTP 测试，断言健康接口为 200 且 JSON 仅含 status=UP，env、configprops、beans 均返回 404。
- [x] 2.4 补齐后端启动说明，使用实际生成的 backend/routelens-bootstrap/target 下应用包验证默认启动、端口覆盖和停止命令。

## 3. 跨模块验收

- [x] 3.1 从干净检出使用独立 Maven 本地仓库执行 `mvn -f backend/pom.xml clean verify`，不预装子模块，留存三个工程成功摘要和非零测试数。
- [x] 3.2 仅复制可执行包到空目录，在无业务服务及 API Key 条件下分别验证默认 8080 和 SERVER_PORT=18080，检查响应与端口释放。
- [x] 3.3 在已占用端口启动第二实例，验证新进程非零退出且提示端口冲突，原实例仍能响应，记录结果。

## 本地验收记录

- Windows 11，Temurin 21.0.11，Maven 3.9.4。JDK 17.0.21 负向构建在父工程 validate 阶段触发 Java 21 版本检查。
- 用临时 Git 索引检出本次 backend 的 9 个文件，空 Maven 本地仓库执行 clean verify，耗时 2 分 2 秒。routelens-parent、routelens-common、routelens-bootstrap 均为 SUCCESS。HealthEndpointTest 执行 5 项，失败、错误和跳过均为 0。
- 只有 bootstrap 执行 repackage，包内含 BOOT-INF/lib/routelens-common-0.1.0-SNAPSHOT.jar。
- 原构建目录与仅含可执行包的空目录均验证 8080 和 18080，健康接口返回 HTTP 200 和 `{"status":"UP"}`。覆盖端口时未额外监听 8080。
- 第二实例占用 18080 失败，退出码 1，日志含 `Port 18080 was already in use`。原实例仍返回 200，测试进程退出后端口释放。
