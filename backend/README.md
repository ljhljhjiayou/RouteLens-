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
