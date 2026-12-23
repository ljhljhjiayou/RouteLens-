# RouteLens 前端

## 本地联调

按[根目录指南](../README.md)完成准备后，在这里执行 `npm run dev:local`，另开终端执行 `npm run check:local`。前者仅在联调模式开放 GET /__local/health，转发到本机 /actuator/health，后者检查直连与代理并分别报告结果。默认 127.0.0.1 的前端端口为 5173、后端为 8080。两个终端的 RL_FRONTEND_PORT 和 SERVER_PORT 必须一致。普通开发和预览不启用代理。

## 独立开发

使用 Node.js 24 和 npm 11。在仓库根目录进入 frontend 后执行以下命令。无需启动后端、中间件或配置密钥。

```sh
cd frontend
npm ci
npm run dev
```

打开终端显示的地址（默认 http://localhost:5173/）。按 Ctrl+C 停止服务。以下命令均在 frontend 中执行。

## 页面

| 路径 | 页面标题 | 导航与内容 |
| --- | --- | --- |
| / | 线路测评 · RouteLens | 产品介绍与计划测评维度 |
| /admin | 管理中心 · RouteLens | 未接入管理功能，可返回首页 |
| 其他路径，含 /admin/unknown | 页面未找到 · RouteLens | 保留原地址，可返回首页 |

管理入口公开可达，未实现授权。后续管理接口需要服务端鉴权。

## 测试与预览

- `npm run type-check` 检查 TypeScript 和 Vue 组件。
- `npm run test` 单次运行路由与组件测试。
- `npm run build` 先检查类型，成功后构建到 dist。
- 停止开发服务，运行 `npm run preview`，打开终端地址（默认 http://localhost:4173/）。预览服务只用于本地验证，完成后按 Ctrl+C。

部署时从站点根路径托管 dist。History 模式需要将未匹配静态文件的前端页面导航回退到 index.html，由 Vue Router 匹配页面。API 和缺失的资源应保留各自的响应，避免返回 HTML。直接双击 index.html 无法验证路由。

## V0.1 浏览器验收

后端离线时，Chrome 在开发服务和独立预览中直达并刷新 `/`、`/admin`、`/missing?x=1`、`/admin/unknown` 均通过。未知地址保持不变。在管理页和未找到页用 Tab 选中“返回首页”，按 Enter 后依次后退、前进，地址、标题和导航同步。首页在 360px 宽度下无横向溢出。

开发环境加载 Vite 客户端、依赖与源码，预览环境只加载页面与构建资源。两次检查均未发现控制台错误、加载失败或业务请求。
