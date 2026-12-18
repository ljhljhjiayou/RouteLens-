# Proposal — RouteLens 产品规划

## Why

中转线路购买者需要判断实际能力是否缩水、高峰期是否可靠、费用是否符合约定，以及上游来源有多少证据支持。一次成功响应无法回答全部问题，RouteLens 将每项结论关联到可复核的测量条件、样本和证据缺口。

## What Changes

- V0.1 至 V1.0 交付公共网站和 Docker 私有化部署。用户自带 API Key，后端执行单线路、双路对照或多模型测评，生成规则报告，并提供 PDF、PNG 和脱敏链接分享。
- V1.1 扩展专项题库及隔离判题。V2.0 在私有化实例内提供分时巡检，长期观察能力与稳定性。
- V3.0 提供社区历史报告库。仅收录公共平台执行的报告，默认勾选贡献，允许发起前关闭。游客发布后无法自行撤回。取消公共排行榜和站点综合排名。
- 本变更定义产品目标和验收边界。各版本通过独立实现变更交付，当前不包含业务代码、部署、付费调用或正式发布。

## Capabilities

### New Capabilities

- `user-management` — [游客权限、邮箱与 GitHub 登录、历史和隐私偏好](specs/user-management/spec.md)
- `route-management` — [协议、模型选择、线路和密钥生命周期](specs/route-management/spec.md)
- `evaluation-engine` — [任务编排、并发、进度、取消与恢复](specs/evaluation-engine/spec.md)
- `model-verification` — [协议特征、双路指纹与来源证据边界](specs/model-verification/spec.md)
- `capability-evaluation` — [混合题库、场景判题及功能完整性](specs/capability-evaluation/spec.md)
- `context-evaluation` — [多位置召回、跨段理解和自适应探测](specs/context-evaluation/spec.md)
- `performance-evaluation` — [串行、固定并发和即时稳定性](specs/performance-evaluation/spec.md)
- `billing-audit` — [用量计量、价格规则和实扣对账](specs/billing-audit/spec.md)
- `scoring-system` — [七维评分、专项评分、风险和证据覆盖](specs/scoring-system/spec.md)
- `evaluation-report` — [规则报告、导出、分享和数据保留](specs/evaluation-report/spec.md)
- `budget-control` — [费用预估、并发预留与停止条件](specs/budget-control/spec.md)
- `scheduled-monitoring` — [私有化分时巡检和告警](specs/scheduled-monitoring/spec.md)
- `community-reports` — [脱敏发布、站点归集、检索与撤回](specs/community-reports/spec.md)
- `admin-management` — [配置版本、运营审核与动态线程池管理](specs/admin-management/spec.md)

### Modified Capabilities

无，项目尚无正式能力规范。

## Impact

未来影响 Web 前端、Java 后端、任务队列、调度、数据保留与公开访问。成本原则是复用请求、限制执行预算、避免平台持续采购模型额度。公共端密钥仅在执行进程内暂存，私有端可授权加密保存。

[设计与决策索引](design.md) · [版本和验收任务](tasks.md) · [技术预研](../../../docs/research/RouteLens-技术预研.md)
