# RouteLens 后端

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
