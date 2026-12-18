# backend-foundation Specification

## Purpose

开发者在干净检出后可以通过一个入口构建完整的后端，在没有模型凭据和外部业务服务时验证独立启动，并通过固定的健康接口判断进程是否正常响应。

## Requirements

### Requirement: 统一构建入口

后端工程 SHALL 提供从仓库根目录调用的 Maven 多模块构建入口，使用 Java 21 构建并验证所有参与模块，无需预先单独安装本项目的子模块。

#### Scenario: 干净环境全量验证
- **WHEN** 开发者使用 JDK 21 和文档指定的 Maven，在依赖仓库可访问的干净检出中执行 `mvn -f backend/pom.xml clean verify`
- **THEN** 构建覆盖父工程、共享库和启动模块，自动化测试实际执行并通过，命令退出码为 0

#### Scenario: 工具链不兼容
- **WHEN** 使用 JDK 17 执行相同构建
- **THEN** 构建在编译前失败并明确提示 Java 21 要求

### Requirement: 单一部署产物

后端 SHALL 只产生一个需要部署的可执行应用包，所依赖的本项目普通库随包交付。

#### Scenario: 脱离源码目录运行
- **WHEN** 仅将可执行应用包复制到空目录并用 Java 21 启动
- **THEN** 无需第二个模块进程、源码树或手工追加类路径即可访问健康接口

### Requirement: 独立启动与端口管理

默认运行方式 SHALL 允许开发者在没有 API Key、数据库、缓存、消息队列及调度中心时启动，默认端口为 8080，可由运行环境覆盖。

#### Scenario: 默认配置
- **WHEN** 未设置应用配置且 8080 空闲时启动应用包
- **THEN** 服务在 8080 响应健康请求，启动过程不发起模型调用或外部业务连接

#### Scenario: 端口覆盖
- **WHEN** 将环境变量 `SERVER_PORT` 设为可用的 18080 后启动
- **THEN** 此实例在 18080 响应健康请求，不额外监听默认端口

#### Scenario: 端口占用
- **WHEN** 指定的监听端口已被另一进程占用
- **THEN** 新进程以非零状态退出并提示端口冲突，不自动改用其他端口

### Requirement: 最小健康响应

服务 SHALL 提供无需凭证的 `GET /actuator/health`，只公开应用健康状态，不泄露内部组件详情、环境变量或凭据。

#### Scenario: 正常响应
- **WHEN** 应用正常启动后发出健康请求
- **THEN** 返回 HTTP 200 和 JSON 对象，唯一字段为 `status`，值为 `UP`

#### Scenario: 管理信息隔离
- **WHEN** 匿名访问 `/actuator/env`、`/actuator/configprops` 或 `/actuator/beans`
- **THEN** 未公开的端点返回 HTTP 404，响应中没有内部管理数据
