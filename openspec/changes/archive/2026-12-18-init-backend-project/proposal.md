# Proposal — V0.1 后端 Maven 多模块工程初始化

## Why

[产品路线任务 1.1](../define-routelens-product/tasks.md) 要求先验证 Java 21 全量构建与健康检查。当前仓库尚无后端构建入口，后续开发者需要能从干净检出独立启动同一份可执行产物。

## What Changes

- 规划在 `backend/` 建立一个 Maven 聚合工程、普通库和唯一启动模块，统一构建、测试和打包。
- 约定无需密钥及外部业务服务的默认启动方式、端口覆盖、最小健康响应与启动失败行为。
- 定义可重复的命令行验收、模块依赖检查和后端启动说明。
- 本次仅生成规划。前端、基础设施编排和前后端冷启动联调分别属于产品任务 1.2–1.4。真实测评从 V0.2 开始。

## Capabilities

### New Capabilities

- `backend-foundation` — [后端构建、独立启动与健康检查](specs/backend-foundation/spec.md)

### Modified Capabilities

无。当前没有已归档的后端基础规范，产品规划中的业务能力保持原范围。

## Impact

后续实现涉及开发者的 Java、Maven 环境、后端工程目录和部署探活入口。沿用单进程部署，暂不增加业务接口、数据库对象、前端或部署配置。RocketMQ 和 XXL-Job 仍属于 V0.1 的独立基础设施工作。

[技术设计](design.md) · [实现与验收清单](tasks.md)
