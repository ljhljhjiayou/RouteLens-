# Tasks — V0.1 前端工程初始化

对应总规划 define-routelens-product 的任务 1.2，范围为建立 Vue 前端、用户与管理路由骨架，验证开发启动和生产构建。下方编号仅用于本变更。中间件和前后端联调分别归总规划 1.3、1.4。

## 1. 工具链和独立启动

- [x] 1.1 在 frontend 建立 Vue 3、TypeScript、Vite 与 npm 工程，提交单一锁文件，验证 npm ci 成功且锁文件未改变。
- [x] 1.2 配置严格类型检查和生产构建顺序，验证 npm run type-check 正常通过，隔离副本中的类型错误使 npm run build 非零退出并定位到源码。
- [x] 1.3 创建挂载入口和开发脚本，编写 frontend/README.md 的环境与启动步骤，按文档在后端停机时打开开发地址并确认页面可渲染。

## 2. 分区路由与测试

- [x] 2.1 建立共用路由表、用户布局和首页，增加组件测试确认 / 显示产品名称、标题和用途，无管理操作或凭据表单。
- [x] 2.2 增加独立管理布局和 /admin 入口，测试直接进入及返回首页后标题与导航同步切换，不呈现管理数据或授权声明。
- [x] 2.3 实现未知路径兜底，测试普通和管理区未知路径均保留地址并可返回首页，运行 npm run test 验证测试数非零且全部通过。
- [x] 2.4 在开发服务中验证直达、刷新、键盘返回及浏览器前进后退，检查控制台与网络无业务请求或加载错误，将路由表和检查结果写入说明。

## 3. 独立生产构建与交付

- [x] 3.1 配置产物预览，补充 README 的构建、预览与 History 回退说明，停止开发服务后按文档从 dist 成功打开页面。
- [x] 3.2 在无 node_modules 和 dist 的干净检出中执行 npm ci、npm run test、npm run build，记录工具链版本、退出码、测试结果及 dist 入口和资源检查结果。
- [x] 3.3 用该次产物独立预览并复核 /、/admin 和未知路径的直达、刷新、导航与请求列表，记录与开发环境的对照结果并停止测试服务。

## 验收记录

- Windows、Node.js 24.18.0、npm 11.16.0，Vue 3.5.48、Vue Router 4.6.5、TypeScript 5.9.3、Vite 7.3.8。
- 本机 `npm run type-check` 退出 0。隔离副本将字符串赋给 number 后，`npm run build` 退出 2，报告 `src/probe.ts(1,7) TS2322`，未生成 dist。
- 通过独立 Git 索引检出 frontend，初始无 node_modules 和 dist。`npm ci` 退出 0，锁文件 SHA-256 未改变。`npm run test` 退出 0，4/4 通过。`npm run build` 退出 0，dist/index.html 引用的 SVG、JS 和 CSS 均存在且非空，三个页面模块均已生成。
- `npm audit --omit=dev` 报告 0 项。完整审计在 Vue Test Utils 的开发依赖链中报告 5 项中风险，`npm audit fix` 未消除，未强制覆盖间接依赖版本。
- Chrome 分别检查开发服务和干净检出产物的独立预览。四条路径的直达、刷新、键盘返回及历史导航结果一致。开发侧加载 Vite 和源码，预览侧仅加载页面和静态资源，均无业务请求、加载失败或控制台错误。服务已停止。详见[前端说明](../../../frontend/README.md)。
