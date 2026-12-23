# Proposal — V0.1 前端工程与双入口路由

对应 [RouteLens 总规划](../define-routelens-product/tasks.md) 的 1.2。

## Why

后端已能独立启动，前端尚无可运行入口。开发者需要在后端停机时也能验证用户区、管理区的导航及生产构建，为后续接入测评、登录和管理功能提供稳定的页面边界。

## What Changes

- 在 `frontend/` 规划一个独立 Vue 3 工程，统一依赖安装、开发启动、类型检查、测试、生产构建和产物预览入口。
- 在同一应用中提供用户首页与管理区入口，支持直达、刷新、返回首页及未知路径兜底。页面明确当前功能范围，不展示虚构的测评结果或管理权限。
- 定义在开发环境和生产产物预览中都可复核的验收场景。本次只编写规划文档。

## Capabilities

### New Capabilities

- `frontend-foundation` — [前端独立运行、分区导航与构建交付](specs/frontend-foundation/spec.md)

### Modified Capabilities

无。现有后端健康接口及部署产物保持不变。

## Impact

后续实现只涉及前端源码、锁文件、测试及说明。中间件归任务 1.3，前后端冷启动联调归 1.4。此处不引入真实鉴权、业务管理操作、测评表单、API Key 输入或付费调用。

[技术设计](design.md) · [实施与验收任务](tasks.md)
