# RouteLens 大模型中转线路测评技术预研

2026-12-18 · 供产品、后端及测试评审 · 方案建议，尚未实施

**建议先交付一份能复核的单线路报告。** 用户选择协议、地址和模型，确认请求上限与费用预估后，看到可用性、响应时间、基础能力和逐项证据。模型来源、能力变化、晚高峰表现、实扣费用需要不同的对照数据，分开下结论。即使一次请求全部通过，也不能认证“真官转”。

[源码索引](#sources) · [协议与上下文](#v) · [能力与计费](#x) · [行为指纹与复算](#l) · [持续监控](#r) · [工程方案](#design) · [验收计划](#plan)

| 用户想知道什么 | 最低可用证据 | 报告可以说什么 | 证据缺失时 |
|---|---|---|---|
| 真官转吗 | 协议轨迹、同版本对照、独立可核验的上游凭据 | 分开描述协议一致性、行为差异、来源凭据 | 没有可信来源证明就写“上游未核实” |
| 有没有缩水 | 同题同参数的配对结果、上下文实际长度与各位置命中 | 指定任务的通过率差、最远通过的测试档 | 单次失败只记录现象 |
| 高峰能用吗 | 同地区、同负载的分时首试记录及采样覆盖 | 指定日期及时区的高峰与非高峰差异 | 即时测评不推断全天 |
| 有没有多扣费 | 计价快照、独立用量依据、逐笔账单或隔离余额 | 可归因的差额和误差范围 | 只核验到 usage 就标“实际扣费未知” |

<a id="sources"></a>
## 1. 来源与复核范围

四个仓库均以 Git 完整克隆到 `E:\java-programs\RouteLens-references`。下文链接固定到本次提交，括号中的行号对应该版本。仓库许可证据来自各自根目录 LICENSE。建议用独立的 Java 实现，并保留算法出处，复用源码或题库前另查对应授权。

| 本地目录及 GitHub 快照 | 提交日期 | LICENSE | 对 RouteLens 最有价值的设计 |
|---|---|---|---|
| [veridrop](https://github.com/canarybyte/veridrop/tree/755ec2c8405015a22e3cf03693fb753528e2d382) | 2026-12-17 | AGPL-3.0 | 一次请求供多个检测器复用 |
| [model-xray](https://github.com/OpenLlamas/model-xray/tree/7fe4c4083f5662df9a806b1a2ae02badaef369b8) | 2026-11-10 | MIT | 区分计量异常、定价差异与实际扣款 |
| [llm_check](https://github.com/ps4398/llm_check/tree/8f45e04fc2d9e90720437bf7018d634f14d9cbc7) | 2026-07-30 | MIT | 同条件重复取样，用分布量化行为差异 |
| [relay-pulse](https://github.com/prehisle/relay-pulse/tree/0cfce72079250352c530930afa2780a9d58b3a1e) | 2026-12-12 | MIT | 有限并发、错峰调度和按时间分桶 |

本次阅读了核心执行路径、判定分支与样本文件，并用独立脚本复算了行为指纹。没有启动四套服务、运行其完整测试套件或使用真实 API Key。下文标明的阈值是仓库实现，不能直接当作实测准确率或 RouteLens 默认标准。

<a id="v"></a>
## 2. Veridrop 如何用一次请求检查多项能力

### 2.1 执行与判分

[Runner](https://github.com/canarybyte/veridrop/blob/755ec2c8405015a22e3cf03693fb753528e2d382/src/relay_detector/core/runner.py#L61-L148) 按模式和模型适用性筛选检测器，分别记录模式排除、模型排除。主动检测器构造请求，经限并发的客户端执行。被动检测器观察这些请求，结束时统一 finalize。没有流式样本时可额外发短请求补测 TTFT。这样检查响应结构和 usage 时无需重复付费。

[CLI](https://github.com/canarybyte/veridrop/blob/755ec2c8405015a22e3cf03693fb753528e2d382/src/relay_detector/cli.py#L390-L402) 先查整轮致命错误，再应用[评分器](https://github.com/canarybyte/veridrop/blob/755ec2c8405015a22e3cf03693fb753528e2d382/src/relay_detector/core/scorer.py#L11-L85)。普通路径排除 skip，按有效权重求算术平均。70 分及以上通过，50 至不足 70 为边缘，低于 50 未通过。严重问题会把“通过”降为边缘，保留数值分。全跳过时函数返回 0。

**迁移时改两个细节。** Runner 整轮超时会为所有主动项构造错误结果，已完成项也可能丢失。RouteLens 应逐项落库，超时只终止未完成项。Runner 取多次流式请求的最小 TTFT，代表最佳响应。RouteLens 应保留所有样本及失败数，展示中位数和样本足够时的 P95。

### 2.2 长上下文测什么

[构造器](https://github.com/canarybyte/veridrop/blob/755ec2c8405015a22e3cf03693fb753528e2d382/src/relay_detector/core/long_context.py#L149-L332) 的标准候选档为 32k、100k、200k。自适应档取 min(32k, 30% 窗口)、50%、95%，过滤低于 1k 及与上一档相差不足 1.5 倍的档位。按随机种子生成三个唯一标记，放到约 10%、50%、90% 处，要求模型复述，以忽略大小写的子串匹配计命中。[OpenAI 档位聚合](https://github.com/canarybyte/veridrop/blob/755ec2c8405015a22e3cf03693fb753528e2d382/src/relay_detector/protocols/openai/detectors/long_context.py#L342-L409) 排除不可判定档，将完整、部分、失败分别映射到 100、66、0 再平均。

这测的是特定长度的**信息召回能力**。目标长度通过字符比例估计，分词器、消息模板、输出预留都会改变实际长度。报告应同时列目标长度、本地分词估算、对端回报、位置命中矩阵。若只有字符估算，应写“约 32k 输入测试”，不能写“确认窗口 32k”。

建议先短文本正对照，再逐档增加。出现 413、上下文超限、限流、有效返回但漏答时分别归类。对漏答档更换随机值并交换位置复测，同步跑直连对照。若两边都漏中段，优先考虑任务难度，仅中转反复丢开头，才提示疑似截断。报告给出已测范围，禁止外推最大窗口。

### 2.3 签名字段的证据边界

[Anthropic 检测器](https://github.com/canarybyte/veridrop/blob/755ec2c8405015a22e3cf03693fb753528e2d382/src/relay_detector/protocols/anthropic/detectors/thinking_signature.py#L114-L160) 在该分支检查 thinking 块和 signature 的存在与长度，最短阈值为 50 个字符。这里没有独立验证签名的密码学有效性。仅凭这个检测项，不能判断上游身份。RouteLens 把它标为“字段完整性”，只存长度与状态，不公开签名内容。

<a id="x"></a>
## 3. Model X-Ray 如何分开测能力与费用

[执行器](https://github.com/OpenLlamas/model-xray/blob/7fe4c4083f5662df9a806b1a2ae02badaef369b8/src/runner.ts#L245-L275) 顺序执行身份、上下文、计费、功能、分词、诱饵、质量和 TTFT 各阶段，由 guard 隔离异常。阶段串行方便确认消费归属，[TTFT 阶段](https://github.com/OpenLlamas/model-xray/blob/7fe4c4083f5662df9a806b1a2ae02badaef369b8/src/probes/ttft.ts#L12-L46) 内仍可区分串行与并发。RouteLens 应允许一般探针并发，余额对账阶段独占同一计费账户，避免把其他探针算进去。

### 3.1 功能支持与任务正确率

[capability.ts](https://github.com/OpenLlamas/model-xray/blob/7fe4c4083f5662df9a806b1a2ae02badaef369b8/src/probes/capability.ts#L17-L85) 根据声明测试视觉、工具及思考能力，区分参数拒绝和暂时无法判断。[quality.ts](https://github.com/OpenLlamas/model-xray/blob/7fe4c4083f5662df9a806b1a2ae02badaef369b8/src/probes/quality.ts#L14-L152) 动态生成算术、序列、字符计数、结构化输出等有标准答案的题，[判分](https://github.com/OpenLlamas/model-xray/blob/7fe4c4083f5662df9a806b1a2ae02badaef369b8/src/probes/quality.ts#L605-L669) 以首次正确率为主，另观察复采样恢复。简单算术适合快速排查明显退化，不能代表复杂编程和推理能力。

RouteLens 使用带版本的题目生成器和本地判题器。相同 seed 生成两路相同题目，交替发送以降低时段偏差。分别保存首次正确、重试正确、请求失败和格式错误。对照表列出双方都对、只有直连对、只有中转对、双方都错四格。有效配对数 n 下，正确率差（中转减直连）等于（只有中转对 − 只有直连对）/ n。按题目配对重采样给出区间，配对不足只展示原始计数。另列“首次正确数 / 全部计划题数”反映用户体验，避免丢弃超时后看起来更聪明。

### 3.2 对账需要三份独立证据

| 层次 | 源码做法 | 可以发现什么 | 仍不能排除什么 |
|---|---|---|---|
| 用量 | [多长度、中英文回归](https://github.com/OpenLlamas/model-xray/blob/7fe4c4083f5662df9a806b1a2ae02badaef369b8/src/probes/billing.ts#L1550-L1620)，比较斜率、截距、拟合度 | 固定模板开销、非线性或跨语言异常 | 没有可信分词基准时，完美线性也可能整体虚高 |
| 定价 | [读取价格和倍率](https://github.com/OpenLlamas/model-xray/blob/7fe4c4083f5662df9a806b1a2ae02badaef369b8/src/probes/billing.ts#L163-L285)，保留模型、分组、缓存信息 | 录入价、公示价及组别差异 | 官方定价和中转商约定价可能不同 |
| 实扣 | [稳定读取余额](https://github.com/OpenLlamas/model-xray/blob/7fe4c4083f5662df9a806b1a2ae02badaef369b8/src/balance.ts#L376-L424)，[检查前置窗口](https://github.com/OpenLlamas/model-xray/blob/7fe4c4083f5662df9a806b1a2ae02badaef369b8/src/probes/billing.ts#L549-L577)，[核验实扣比](https://github.com/OpenLlamas/model-xray/blob/7fe4c4083f5662df9a806b1a2ae02badaef369b8/src/probes/billing.ts#L1820-L1836) | 独占窗口内的可归因差额 | 同账户其他并发、延迟结算、单位错配 |

[补采分支](https://github.com/OpenLlamas/model-xray/blob/7fe4c4083f5662df9a806b1a2ae02badaef369b8/src/probes/billing.ts#L854-L879) 根据余额最小刻度设置 3 倍门槛和 5 倍目标，太小时有可能增加长请求。RouteLens 默认不为提高信噪比擅自增加付费请求。先显示可检测的最小差额，精度不足就给出原因。

**推荐核算方式**（假设按百万 Token 定价，输入分类互斥，价格已含分组倍率）

```text
理论费用 = (未缓存输入 × 输入价 + 缓存读 × 读价 + 缓存写 × 写价
           + 计费输出 × 输出价) / 1,000,000 + 按次费用
实际费用 = 同币种期初余额 − 已结算期末余额
偏差率   = (实际费用 − 理论费用) / 理论费用
```

若 usage 输入已包含缓存命中，先拆分，推理 Token 同样避免重复计算。按阶梯价时按合同选择区间。金额使用 BigDecimal，固化币种、倍率、舍入和价格时间。理论为零不计算比率。优先按 request ID 关联账单，只有余额时要求独立账户、前后稳定、无充值退款及其他消费。账单滞后、重试未明、精度不足时输出“无法归因”。系统锁只能约束本平台，无法阻止外部用同一账户消费。

举例，10,000 个未缓存输入按每百万 1 美元，1,000 个输出按每百万 5 美元，理论 0.015 美元。实扣 0.018 美元，差 0.003 美元即高 20%。若余额只精确到 0.01 美元，该差额无法靠余额可靠辨认。若只有对端 usage，最多能说“按对端用量计算的账单差额”，用量本身仍待核实。

### 3.3 分数和覆盖率

[scoring.ts](https://github.com/OpenLlamas/model-xray/blob/7fe4c4083f5662df9a806b1a2ae02badaef369b8/src/scoring.ts#L4-L165) 给计费、质量各 25，身份、上下文各 15，功能 10，分词 5，TTFT 与诱饵为 0。这些是相对权重。可评分权重占范围内权重低于 60% 时不出总分，正常正分路径使用加权几何平均，并有分项封顶和失败约束。值得借鉴的是独立展示覆盖率。不能把未核实实扣换算成一个看似可靠的计费高分。

<a id="l"></a>
## 4. LLM Check 的行为指纹有多大区分力

### 4.1 从回答到分布

[engine.py](https://github.com/ps4398/llm_check/blob/8f45e04fc2d9e90720437bf7018d634f14d9cbc7/src/llm_fingerprint/engine.py#L180-L292) 对每类问题重复请求，保留原文、规范化值、用量和耗时。[normalize.py](https://github.com/ps4398/llm_check/blob/8f45e04fc2d9e90720437bf7018d634f14d9cbc7/src/llm_fingerprint/normalize.py#L113-L245) 依题型提取数字、颜色、星期等，避免把大小写或格式差异当成不同答案。参考分布和样本分布按题型对齐，使用 [JSD](https://github.com/ps4398/llm_check/blob/8f45e04fc2d9e90720437bf7018d634f14d9cbc7/src/llm_fingerprint/jsd.py#L79-L174) 逐题比较，再等权平均。

令 P、Q 为归一化频率，M=(P+Q)/2。JSD = ½ KL(P‖M) + ½ KL(Q‖M)，对数底为 2，零概率项贡献 0。相同分布为 0，完全不重叠为 1。仓库均值 ≤0.25 判 MATCH，超过 0.25 至 0.35 为 UNCERTAIN，更高为 MISMATCH。0.2 不能解释成“80% 概率是真模型”。

**需要修正的边界。** [compare](https://github.com/ps4398/llm_check/blob/8f45e04fc2d9e90720437bf7018d634f14d9cbc7/src/llm_fingerprint/engine.py#L284-L292) 跳过没有样本分布的题型，[jsd_mean](https://github.com/ps4398/llm_check/blob/8f45e04fc2d9e90720437bf7018d634f14d9cbc7/src/llm_fingerprint/jsd.py#L155-L174) 对空集合返回 0，再由阈值映射成 MATCH。[上层](https://github.com/ps4398/llm_check/blob/8f45e04fc2d9e90720437bf7018d634f14d9cbc7/src/llm_fingerprint/engine.py#L366-L380) 会为缺失项追加警告。若所有题型均不可比，RouteLens 应在调用判定函数前直接返回 INCONCLUSIVE，不能仅靠警告纠正标题。

[forensics.py](https://github.com/ps4398/llm_check/blob/8f45e04fc2d9e90720437bf7018d634f14d9cbc7/src/llm_fingerprint/forensics.py#L120-L214) 在至少五条样本中，最高频答案占比达到 60% 会触发缓存信号，前后半分布差异也用于提示后端变化。硬币题只有两种答案，五次有效回答必然至少有一种出现三次。因此该规则在这个例子里必然触发，不能单独证明缓存。建议按题型建立同模型重复采样的正常波动范围，并结合重复响应标识、时延及新随机输入做交叉检查。

### 4.2 离线复算记录

使用 [refs/samples](https://github.com/ps4398/llm_check/tree/8f45e04fc2d9e90720437bf7018d634f14d9cbc7/refs/samples) 中六份分布，独立实现同一 JSD 公式。按文件名两两组合，每对有 8 个共同题型，共 15 对、120 个单题分布比较。脚本含相同分布与不相交分布两个断言。

| 结果 | 数量 | 样本文件名举例 | 平均 JSD |
|---|---:|---|---:|
| MATCH | 0 | 无 | — |
| UNCERTAIN | 3 | kimi-k3 与 openai-gpt-56-luna | 0.2816 |
| MISMATCH | 12 | claude-opus-5 与 grok-4-5 | 0.6060 |

距离最近的明确 MISMATCH 为 0.3523，只比阈值高 0.0023。六份文件的 base_url 均指向 api.venice.ai，并非六家厂商分别提供的官方认证样本。不同文件名也不能证明底层一定不同。没有同一模型独立重复采集的对照组，**不能由 12/15 推出 80% 检测准确率**。

在 RouteLens 根目录运行 [replay-jsd.mjs](./replay-jsd.mjs)，仅需 Node.js，默认读取同级克隆目录。可选首个参数指定样本文件夹。

```powershell
node docs/research/replay-jsd.mjs
```

### 4.3 怎样在 RouteLens 校准

1. 固定协议、模型快照、system 消息、temperature、top_p、输出上限、推理设置和题库版本。记录未被接口支持的参数。指纹题用随机采样，确定性能力题另设配置。
2. 分时采集直连 A、独立直连 B、已知其他模型 C 和待测 D。用 A/B 看同模型波动，A/C 看区分度。按天留出验证集，禁止用同一批样本选阈值又报准确率。
3. 对各题型分别记录有效数、解析失败率、拒答和错误。只在样本量、题型覆盖和参数匹配达到预先校准要求时比较。逐题重采样，报告均值和区间，区间跨界时保留不确定。
4. 模型版本或官方基线变化后重新校准。多个时段偏离只提示“行为漂移”，量化、网关提示、采样器变化、模型替换都是可能原因。

成本示例：8 类题每类采 50 次是单端 400 次，双端 800 次，尚未算重试。此项放入深度模式，默认快速测评不启动。基线可按完整参数指纹复用，报告显示来源和采集时间。

<a id="r"></a>
## 5. RelayPulse 如何识别晚高峰问题

[调度器](https://github.com/prehisle/relay-pulse/blob/0cfce72079250352c530930afa2780a9d58b3a1e/internal/scheduler/scheduler.go#L435-L596) 用按下次运行时间排序的堆管理任务，按组错开初次运行时间，以信号量限制并发。[再次入队](https://github.com/prehisle/relay-pulse/blob/0cfce72079250352c530930afa2780a9d58b3a1e/internal/scheduler/scheduler.go#L790-L853) 按计划时间推进并处理落后情况。单机首版用数据库保存 next_run_at，定时领取到期任务即可。保存计划时间与实际开始时间，防止本地排队被误算成线路变慢。

[探测器](https://github.com/prehisle/relay-pulse/blob/0cfce72079250352c530930afa2780a9d58b3a1e/internal/monitor/probe.go#L261-L515) 总尝试次数为 1 + RetryCount。每次请求注入变量，记录响应头和读取正文耗时，按 [HTTP 状态与慢阈值](https://github.com/prehisle/relay-pulse/blob/0cfce72079250352c530930afa2780a9d58b3a1e/internal/monitor/probe.go#L816-L866) 分类，再结合预期内容校验。响应可以是 [SSE 拼接文本](https://github.com/prehisle/relay-pulse/blob/0cfce72079250352c530930afa2780a9d58b3a1e/internal/monitor/probe.go#L979-L1040)。此处累加各次请求耗时，退避等待不在对应的累加项内，既不是首个文本的到达时间，也不等于用户等待总时长。

[时间线](https://github.com/prehisle/relay-pulse/blob/0cfce72079250352c530930afa2780a9d58b3a1e/internal/api/timeline.go#L47-L117) 按桶统计，缺失桶标 -1，权重可用率为 (绿数 + 黄数 × 降级权重) / 已采样数。建议 UI 将“请求成功率”和“加权健康度”分开。例如 10 次首试中 7 正常、2 慢但成功、1 失败，黄色权重 0.5 时成功率为 90%，健康度为 80%。失败那次重试成功后最终成功率为 100%，首试仍为 90%。

### 5.1 RouteLens 的测量口径

| 指标 | 起止或分母 | 处理特例 |
|---|---|---|
| 首个可见文本延迟 | 单调时钟记录请求发出至首个非空可见文本增量 | 忽略角色、空块、心跳，思考与工具事件单列。非流式写“不适用” |
| 整次等待 | 首次发起至最终完成，包括退避 | 调度排队另记，保留各次 attempt |
| 输出速度 | 可见输出分词数除以生成时间，若从首个文本块起算则扣除首块 Token | 仅一个块、时间为零或无法分词时不报精确 TPS。块数不等于 Token 数 |
| 首试成功率 | 首次协议完成且满足最低内容条件的次数 / 已发出首试数 | HTTP 200 空体、SSE 错误或不完整终止独立记因。答题答错另计能力 |
| 采样覆盖率 | 实际执行的计划点数 / 计划点数 | 停机不填绿，历史无样本显示空白。鉴权错误单列并暂停 |
| 高峰差异 | 同时区、地区、模型、并发档、题型下分时比较首试失败率、P50/P95 | 同时展示样本量、429、5xx、超时和流中断。小样本仅列原值 |

例如以 Asia/Shanghai 的 19:00–23:00 为用户可改的高峰窗口，每 15 分钟探测一次，7 天计划 672 次，其中高峰 112 次。漏采 12 个高峰点，实际 100 次，5 次首试失败。报告写“高峰覆盖 100/112，首试成功 95/100”，不能把漏采算成故障。非高峰使用相同口径，工作日和周末分开。单地区监控反映该探测点到线路的体验。

<a id="design"></a>
## 6. RouteLens 工程方案

### 6.1 先把四种证据放在同一份报告里

建议 Java 21、Spring Boot、MySQL、WebClient、Vue 3 + SSE，先做模块化单体。首版仅选 OpenAI 兼容 Chat Completions 流式文本，独立适配 Responses、Anthropic、Gemini。原因是事件、用量字段及结束条件不同，统一成字符串会丢失判断依据。

```text
Vue -> POST /evaluations/preview -> Plan (requests, tokens, estimated cost)
    -> POST /evaluations         -> Job -> Worker -> Probe -> ProtocolAdapter
                                          |                     |
                                          |            StreamEvent / Usage
                                          v                     v
GET /evaluations/{id}/events <- Progress <- Attempt + Evidence <- Observer
GET /reports/{id}            <- Report   <- RuleEvaluator + Baseline + Price
```

| 模块 | Java 接口建议 | 关键约束 |
|---|---|---|
| 计划 | EvaluationPlanner.preview | 展开所有主动请求、对照请求和最坏重试次数，给出价格来源和未知费用 |
| 执行 | Probe.execute、ProtocolAdapter.stream | 统一事件包括首字节、可见文本、工具、思考、用量、完成、错误。每个响应流只订阅一次 |
| 观察 | ResponseObserver.accept | 从同一事件提取时间、协议和用量，不能私自再发请求 |
| 判定 | RuleEvaluator.evaluate | 输入仅为脱敏证据与版本化规则，返回状态、依据、限制，支持离线重算 |
| 报告 | ReportAssembler.build | 浏览器和导出文件共享同一快照，进度断线按事件序号续读 |

任务状态建议 `QUEUED → RUNNING → SUCCEEDED / PARTIAL / FAILED / CANCELLED`。任务完成表示测评过程结束，与线路好坏分开。单项分别为 PASS、WARN、FAIL、INCONCLUSIVE、SKIPPED，记录原因码。一次超时可同时是稳定性失败、能力无法判定。没有可判项时禁止给总分。

### 6.2 最少需要持久化的数据

| 表 | 主要字段和索引 | 用处 |
|---|---|---|
| evaluation_job | id, owner_id, plan_hash, idempotency_key, route_alias, model, params, state, budget, reserved, spent | 唯一键 (owner_id, idempotency_key) 防重复提交 |
| probe_attempt | job_id, probe_id, case_id, side, attempt_no, planned_at, started_at, first_text_ms, duration_ms, http_status, finish_reason, usage, error_type | 前五列唯一。side 区分直连与中转，通过 job_id 关联线路，按时间查询 |
| finding | job_id, rule_version, metric, status, reason, evidence_ids, numerator, denominator | 从报告定位到请求及分母 |
| baseline_snapshot | source, model_revision, params_hash, suite_version, sample_count, histogram, collected_at | 检查可比条件，冻结基线 |
| billing_window | job_id, price_snapshot, currency, resolution, before_value, after_value, expected, actual, contamination | 保存误差和无法归因原因 |
| report_snapshot | job_id, revision, generated_at, summary_json, evidence_hash | 规则更新另存版本，保留原结论 |

执行前按任务和账户预留预估费用并限制请求次数、最大输出及并发。请求发出后若超时，保留待核实费用，不自动释放并重发。任务重启只恢复明确未发送的项。费用预估无法约束中转商实际扣款，建议使用单独限额 Key。取消停止派发，已发请求仍可能计费。

即时任务的 Key 默认仅驻留执行进程内存，不进数据库、队列、报告和日志。进程重启标为需要重新授权。持续任务另做用户授权的密钥托管或本地执行器。仅允许授权的公网 HTTPS 目标，校验解析后实际连接地址，阻止内网、回环、链路本地和跨域重定向携带凭据。直连与中转凭据分开绑定，分享仅含白名单字段，默认隐藏地址、原始正文和账单标识。

### 6.3 建议报告首页（合成示例）

> **本次线路可用，来源与实扣尚未核实。** 20 次请求有 19 次首试成功，1 次被限流。19 次成功请求的首个可见文本延迟中位数为 810 ms。仅测了 10 分钟，无法评价晚高峰。
>
> 约 32k 档三处信息均召回，100k 档因预算未执行。没有同版本官方对照，不判断能力是否下降。接口返回了用量，但没有账单，实扣金额未知。

每项展开后显示时间、探测地区、题库版本、计价版本、参数摘要、证据编号和复测建议。首版不发布综合排名。后续若引入评分，仅同测试计划、同规则版本和足够覆盖的结果可横比，来源与实扣始终单独展示。

<a id="plan"></a>
## 7. 建议的 OpenSpec 迭代与验收

以下是候选 Change，尚未创建。先用模拟服务复现异常，真实付费测评独立开关。

| 顺序与 Change | 交付内容 | 可执行验收场景 |
|---|---|---|
| 1. add-route-smoke-report | 前后端最小闭环，计划预览、异步任务、SSE、证据报告 | 模拟服务先发角色、空块和思考，800 ms 才发可见文本。TTFT 接近 800 ms。另一路 200 后中断不能记成功。重复提交仅建一任务 |
| 2. add-paired-capability-tests | 动态题、配对判题、长文本 | 相同 seed 两侧题目一致。移除开头标记，只报开头缺失，429 不计答错。预算用尽不发下一档 |
| 3. add-peak-monitoring | 计划点、限并发、时段对比 | 用第 5 节样例验算 90% / 80% / 100%。停机产生缺口，重启不集中补发 |
| 4. add-billing-reconciliation | 先接一个站点的账单导入，再做余额适配 | 用第 3 节样例验算差额，混入其他消费、舍入过粗、缺少结算信息时不判多扣 |
| 5. add-behavior-baselines | 指纹采样、基线、漂移提示 | 同分布为 0，完全分离为 1，无共同题型为不可判。基线版本变化须重新比较，六份样本复算结果一致 |

**首个变更的验收重点**是让报告里的每个数字能回到某次请求。用模拟服务冻结时间、返回事件与 usage，验证流解析、失败分类、请求次数、预算和脱敏。随后再用获授权的独立限额 Key 做受控试跑，记录地区、网络、样本量与成本。只有取得同版本直连对照和可归因账单后，才评估误报率和扣费准确性。
