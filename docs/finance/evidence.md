# 基线、源码与复用审计

> 「这件事今天就能做，还是仅有一个看起来相似的实现？」

2026-12-23 · [设计入口](README.md) · [实现边界](architecture.md) · [行业与数据来源](data.md) · [验收证据](acceptance.md)

[LinkMind 现状](#linkmind-的真实链路) · [daily_stock_analysis](#daily_stock_analysis-值得借什么) · [直接依赖许可](#许可及是否直接搬代码) · [情报终端](#marketintelligenceterminal-的边界) · [独立复核](#本次复核了什么)

以下路径和行号固定在表内提交。后续重构按类名、方法和测试断言定位。代码证据、本地记录、公开文档和本次独立复算分开报告。没有启动三个应用、执行项目测试套件、读取运行密钥、连接个人投资账户或请求付费数据。原研究记录的核查起点为干净工作区。本次独立审查起点 L 为 7 份已跟踪文档修改及 6 份新增文档，未见其他变更。基线是本机 checkout，没有用线上默认分支代替。

| 简称 | 仓库与版本 | 核查入口 |
| --- | --- | --- |
| L | LinkMind `92de18123abb5cd68823d2c26f55ee05c389e3d6` | [AGENTS](../../AGENTS.md)、[大道至简](../simplicity.md)、[运行链](../agent/README.md)、[连接器](../connector/README.md)、[财务工具](../connector/financial-analysis.md)、[Web](../frontend/README.md) |
| D | 同级 `daily_stock_analysis`，本机 `d4d95facba18872163b5a1a9162d0fb04cead98a`，[上游](https://github.com/ZhuLinsen/daily_stock_analysis) | `AGENTS.md`、`docs/analysis-context-pack.md`、`docs/screening-engine.md`、`docs/decision-signals.md`、`docs/alerts.md`、`docs/agent-trajectory-eval.md` |
| T | 同级 `MarketIntelligenceTerminal`，`965da8a5db88fa48fea81e70356210a8ea44cdfe` | `AGENTS.md`、`docs/product-design.md`、`contracts.md`、`data.md`、`filings.md`、`provider-coverage.md`、`assistant-evidence.md`、`studio.md` 和 `analytics.md` 均按该仓 docs 目录定位 |
| F | 同级 `reference/frontend/FreeHand`，`a60d2bf0c0f1d26d81b2767942be0ee86b394fa9` | [参考约定](../../../reference/README.md)及[可视化实看、源码与许可证](../frontend/generative-ui.md#哪些设计值得采用) |

## LinkMind 的真实链路

L 的 Java 路径相对 [backend/src/main/java/com/linkmind](../../backend/src/main/java/com/linkmind)，测试对应 [test/java/com/linkmind](../../backend/src/test/java/com/linkmind)。Java 21、Boot 4.1.2、MyBatis 3.5.19 与 mybatis-spring 4.1.0 以 [pom.xml](../../backend/pom.xml) 9、18、41–48 行为准。早期架构记录中的备选版本不当作运行事实。

| 基线位置 | 已实现的约束 | 扩展或保留 |
| --- | --- | --- |
| `agent/ConversationScheduler.java:59`、`ConversationExecutor.java:31–68`、`ModelStep.java:31–54,140–142` | 领取轮次、组装输入、调用模型、保存提案、调工具、续跑或终止。纠正可以改变下一步 | 复用统一循环。无独立股票意图分流或金融 Agent 入口 |
| `agent/tool/AgentTool.java:54–75`、`ToolRegistry.java:14–58`、`ToolDispatcher.java:25–79` | scope 区分个人、外部来源、当前权限。纯文本兼容协议无工具。GATE、PRIVATE_READ、独占、并发与预算有既有语义 | 通过 Provider 宣告能力，只接受已送给本步模型的定义。不能以 UI 入口合并来取消后端隔离 |
| `conversation/context/InputGuard.java:93–109`、`conversation/tool/LocalTool.java:10–20`、`ToolExecution.java:33–41,97–122`、`LocalReadTool.java:36–44` | 派发重验和本地事务内执行。`transientReceipt` 决定 PRIVATE_READ，`retainReceipt` 决定是否再存回执。两者含义不同 | 本地不联网。工具交给模型的数据、留存与读者显示须各自有权。`retainReceipt=false` 不能证明未送模型 |
| [FinancialAnalysis.java](../../backend/src/main/java/com/linkmind/finance/FinancialAnalysis.java) 20–53、79–134 | `allowed && webOwner()`，只有本人 Web 的 MAIN/CHAT，排除本人渠道来件与 Worker。最多 8 期日历季度、累计或全年。字面量即使与原文相等也未核验。使用 Decimal | 保留 v1 可比性、输入验证与直接问答。没有自动核主体、单位、财年、准则、附注和重述关系 |
| `connector/ConnectorMapper.java:188–202`、`finance/FinancialAnalysis.java:114–134` | 同 owner、当轮、成功且已交付、可见、连接启用和版本有效，按 requestId 和回执 data 路径解析，至多 12 份来源 | 不放松旧引用。研究跨轮依靠独立授权的事实版本。当前回执路径还不能证明来自原始报告的正确行 |
| `finance/FinancialAnalysis.java:136–182,184–216` | 同期同比、非正基期处理、相邻流量相减、经营现金转化、两项勾稽。年末 FCFF 最多 20 期，WACC 和 g 各上下 100bp，过滤无效格，输出 EV 及两段现值 | 提取纯函数和测试。缺股权桥、非自然财年、行业模型、原始报表映射。不能拿 EV 当目标股价 |
| `connector/execution/ConnectorCapabilities.java:24–96`、`ConnectorTools.java:72–77`、`ConnectorActions.java:126–139,202–217,518–536`、`ConnectorMapper.java:295–316` | 发现、限定并发读、当轮符合条件的复用和强制刷新。响应可能为空。观察需要明确只读等条件，基线 watch 由 Worker 使用，间隔受 60–86400 秒限制 | 引用现有连接授权与回执，增加字段用途和跨通道语义去重。预置 [bundles](../../backend/src/main/resources/connectors/bundles.json) 不是实测权益 |
| `connector/execution/WatchSnapshot.java:17–72`、`WatchSnapshotTest.java:19–82` | 只在可确认的分页契约下翻页，未通过的部分快照不能推进完整基线，有标识行次序变化不算新变化 | 可直接复用进度和快照校验，新增财务事件订正、语义转变和披露时间 |
| `conversation/work/WorkTools.java:21–32,60–74`、`WorkService.java:164–204,311–341`、`WorkSchedule.java:32–52` | MAIN 接单，独立 Worker 有授权和版本，周期受理为 WAITING，Worker 可等待、更新和报告。每周排期，过期两分钟记 MISSED | 复用任务控制。统一对话下的 CHAT 接单、季报观察与补收必须另验，不能误称已具备 |
| `conversation/context/ConversationContext.java:21–42`、`model/responses/ResponsesProtocol.java:37` | Worker 不自动装载本人背景。OpenAI 请求禁用 store 的字段不等同于供应商无日志或不保留数据 | 对 OpenAI、DeepSeek 的真实序列化输入、压缩、重试与附件逐一做出口测试，不能只检查最终 UI |
| `conversation/turn/TurnJournal.java:101–110`、`TurnCompletion.java:33–68`、`conversation/session/ConversationHistory.java:58–74,140–153,181–205`、`frontend/src/Chat.tsx:143–176,674–710` | 历史、SSE、回执公开投影、终态、纠正和回复位置均有依据。消息复制仍读文本，财务交互结果没有现成通道 | 复用快照和终态重载。新增消息级受权结果，详见[前后端映射](../frontend/generative-ui.md#怎样接入现有消息) |

**现有验证的含义。** `FinancialAnalysisTest.java:22–105` 包括仅本人、无永久回执副本、现金转化与残差、存量不减、缺期不跳、年度与前三季反序、年末折现及非法输入。`InputGuardDatabaseTest.java:103,130,162,199,254,278` 覆盖流式纠正、撤销、派发重验和引用失效。`WorkScheduleTest.java:20–103` 覆盖时区、跳时、重叠、错过与 MAIN 限制。变更接单入口时保留「Worker 不可自行接单」的意图，把原来 MAIN 独占的测试细分为授权桥接和禁止路径。

### 独立审查发现的接入边界

下表列出仅按原设计最容易漏掉的调用点。行号仍指 `92de181`。具体修法详见[工程契约](architecture.md)与[验收矩阵](acceptance.md)。

| 源码与现有断言 | 会被哪条反例推翻 |
| --- | --- |
| `frontend/src/main.tsx:179–185,374–484`、`HistorySearch.tsx:90–100`、`Chat.tsx:354–357,643,737,757–760`、`resources/com/linkmind/conversation/ConversationMapper.xml:5–29` 与 `conversation/session/ChatHistoryMapper.java:134` | 列表已含 MAIN 和 CHAT，客户端再次过滤。输入关键词后服务端仅搜 CHAT。只删导航会漏掉旧 MAIN、助手已删除时的新建、发布提示、回执与事项。现有 `scripts/replay-conversations.mjs:98,375` 仍等待独立按钮 |
| `conversation/work/WorkService.java:108–150`、`WorkMapper.java` 的 `createWorker / discover`、`WorkContext.java:17–26`、`conversation/context/InputGuard.java` 的 `validGrant`、V6 | CHAT 事项查询直接为空，接单传调用行的 accessVersion，Worker 却复制 MAIN 授权。仅增加工具发现会被执行重验挡住，版本偶合也不能视为授权。MAIN 已有事项摘要可能进入本人渠道来件，须隔离新增 Web 私有事项 |
| `conversation/assistant/AssistantController.java:20–35`、`AssistantMapper.busy`、`SessionService.main`、`channel/ChannelInbox.java:248`、`conversation/channel/ChannelTurns.java:129` | D17 忙碌时返回冲突，基线检查运行和排队的 MAIN、ACTIVE 和 WAITING 事项。D16 无全局启停。只在 UI 阻止新建无法拦住渠道来件触发 `insertMainIfMissing`。重置后 PAUSED 事项也不得复活 |
| `connector/execution/ConnectorActions.java:108–141`、`ConnectorCapabilities.java:24–96`、V60_2 的 `connector_current_operation`、`ConversationMapper.xml:905` 的 `recoveryTools` 与 `conversation/context/StepContext.java` | v1 引用还受一日、更新输入与来源有效性约束。`describe` 可按同会话操作读许可内旧结果，中断恢复对每个来源轮可重用最多 12 条符合条件的成功回执。禁 v1 跨轮远不足以限制这些路径。`FinancialAnalysisTest` 用空 Mapper，没有测 SQL 或真实连接器响应 |
| `agent/ConversationExecutor.java:43–65`、`agent/tool/ToolDispatcher.java`、`conversation/turn/ModelRequests.java`、`agent/context/RequestContext.java:60–94`、`conversation/session/SessionService.java:118–193,337,364` | DIRECT 成功仍走终态，失败可继续调模型。delta 和 reasoning 能早于终态入账。普通附件名、预览、分支复制和首句标题可能先于结果投影发生。工具名与角色不足以证明发言者或读者。检查 `model/IntegrationTrace.java` 只限隔离合成账号 |
| `frontend/src/Chat.tsx:119–218`、`main.tsx:451,550`、`api.ts:12`、`account/AccountWebConfiguration.java:32–44`、`AccountAccess.java:85` | SSE 只连运行轮，隐藏 Chat 可仍挂载，同浏览器通知不管另一台设备。已完成结果须单独复核。非读请求核 Origin，Owner 请求头仅校验与登录一致 |

## daily_stock_analysis 值得借什么

**具体反驳。** 用户举例的腾讯 59 分、347.52/347.32，以及宁德时代缺财报和公告仍生成技术性结论，是特定输出反馈，未在这次复现。代码能解释为何出现这种倾向，不能证明全部策略一律如此。短周期交易者关心可执行的触发、失效、止损、流动性和迅速扫描，一致格式和风险纪律有实际用途。对五到十年的经营判断，缺新闻、报表或增长证据时继续给均线附近的分币买点，容易把计算精度误当判断可靠性，也不能用来评判长期内在价值。反过来，长期叙事若不写失效条件，同样容易自我强化。

| 机制与证据 | 取舍 |
| --- | --- |
| `src/analyzer.py:2568–2573,2663–2680` 有 MA5/10、MA20 与整数/前高目标示例。`src/agent/factory.py:205–223` 的旧提示只对应隐式内置 bull_trend 回退。`strategies/growth_quality.yaml:27–34` 另含经营质量线索 | **舍弃**默认技术打分、精确操作位和自动止损。**移植方法**中的反例、量价异常解释和质量问题，不搬完整提示、固定权重或 required_tools |
| `data_provider/base.py:419,702–741,895–973,1964–2067,2096,2704,4710` 统一获取、市场选择、健康与失败回退，日线、行情、基本面能力分开 | **移植契约**，按能力、市场、授权、质量排序，统一批量和诊断。**重设计**为小型适配器，不照搬超大 manager、全局优先级和隐式网络补取 |
| `data_provider/hithink_fetcher.py:2–8,63–67,114–130,514–528` 优先级 100，仅沪深北普通 A 股不复权历史日线兜底。`tests/test_hithink_daily.py:76–109,144–204,242` 覆盖无 Key、不支持标的不出网、零收盘、冷却、前源失败才调用 | **移植断言**。不能把上游 Fuyao 的完整产品能力记到 D 上，不能据此声称港美、ETF、基本面或实时报价可用 |
| `src/schemas/analysis_context_pack.py:38–104` 的 available、missing、not_supported、fallback、stale、estimated、partial、fetch_failed，`src/services/analysis_context_builder.py:78–113` 和 `tests/test_analysis_context_builder.py:110,363,432,560` | **直接采用原则**，构造器只读已有材料、零取数和零存储依赖。**重设计**质量维度让备用来源与过期等标记可共存。删除以短线模块填满程度代表研究质量的口径 |
| `src/core/pipeline.py:5022–5040`、`src/analysis_context_pack_overview.py:28,106,139`、`src/analysis_context_pack_prompt.py` 从同一包分别生成提示与概览 | **移植分离**，增加实际送出的字段、模型看过的版本与用户最终引证审计。概览不证明模型实际收到什么 |
| `src/services/screening/pipeline.py:55–102,275–292,804–876`、`screening_funnel_service.py:54,120,157`、`src/schemas/factor_contract.py:155–180` 有过滤说明、选股到自选和批量分析、因子定义/版本/单位/窗口 | **移植**样本漏斗、剔除原因、因子血缘。**舍弃**默认榜单到用户决策的自动转化。历史成份、缺值与可比口径要在筛选前约束 |
| `src/services/decision_signal_service.py:868–871` 期限默认盘中或 3d，`research_artifact_service.py:18–64,164–185,275–298` 有论点、证据、从止损等生成的失效条件 | **重设计**为企业假设、竞争性解释、观测期限、事件触发、订正和人工判断。不得将旧信号分数映射成长期信念强度 |
| `src/services/decision_signal_outcome_service.py:93–110,348,446`、`src/core/backtest_engine.py:199–215,934–943` | **借评估，舍弃组合解释**。v1.2 把同日 long 等权成组，cash 不稀释主动交易期望，旧 v1/v1.1 保留逐样本复利。不同日期的持有窗仍会重叠，也缺每次资金与真实成交约束，不能当真实净值 |
| `src/scheduler.py:350,560,656–705`、`src/services/alert_worker.py:107,302–348`、`alert_indicators.py:137,233–315` | **借**规则语义键、冷却、重启与独立提醒。**复用 L 的 Work**，禁止另起 D 的调度器、通知端或 MA/RSI/MACD 默认触发 |
| `src/agent/risk_override.py:59–81,207,241,333` 与 `tests/agent/test_risk_override_application.py` | **借**风险优先、记录触发和变化原因。风险审阅提供反证和证据质量，不能由固定降级规则直接改用户决定 |
| `evals/agent_trajectory/metrics.py:225–305`、`tests/test_agent_trajectory_metrics.py` 和 `docs/agent-trajectory-eval.md:3–12` | **借**参数规范化、失败、重复、重试、范围泄漏和多阶段可观测性。上游明说是报告器。不要把工具名称命中率当质量，安全和算术单独做硬断言 |

### 许可及是否直接搬代码

D 根 `LICENSE` 为 MIT，保留版权和许可声明。`THIRD_PARTY_NOTICES.md:6–21` 明列部分 `src/services/screening/**` 与 YAML 为 AlphaSift 派生，按逐文件头及该目录 Apache-2.0 处理，保留声明、适用 NOTICE 和修改说明。MIT 仓库不能覆盖第三方文件或数据权利。**本设计不把 D 的运行时代码、策略、服务、SDK 或真实报告复制进 L。** 适合移植的是测试向量、接口思想与判据，逐字采用仍须复查文件来源。

只读对照 D `requirements.txt` 与本机 `.venv/lib/python3.12/site-packages/*.dist-info/METADATA` 及可用的 LICENSE。下表覆盖该清单的直接包，版本为本机记录，不能外推到所有平台、二进制、子依赖、服务条款和未来锁版。归组按包声明。

| 声明 | 本机包和版本 |
| --- | --- |
| MIT | efinance 0.5.9、akshare 1.19.5、tickflow 0.1.27、SQLAlchemy 2.1.10、schedule 1.2.2、lark-oapi 1.10.0、pypinyin 0.56.0、openpyxl 3.1.5、json-repair 0.64.10、PyYAML 6.0.5、tavily-python 0.8.5、tiktoken 0.11.0、google-search-results 2.4.2、markdown2 2.5.6、imgkit 1.2.3、dingtalk-stream 0.24.3、wecom-aibot-python-sdk 1.0.2、discord.py 2.7.1、newspaper3k 0.2.8、fastapi 0.168.4、fastapi-guard 8.1.2、fxmacrodata-public-client 0.1.0 |
| Apache-2.0 | tenacity 9.2.1、exchange-calendars 4.13.4、yfinance 1.9.0、futu-api 10.8.6808、requests 2.34.2、fake-useragent 2.2.0、PyNaCl 1.6.2、python-multipart 0.0.37 |
| BSD-3-Clause | python-dotenv 1.2.4、pandas 3.1.2、httpx 0.29.0、lxml_html_clean 0.4.9、uvicorn 0.58.0 |
| 其他 | TA-Lib 0.8.4 包内 BSD-2-Clause，原生库另查。mini-racer 0.14.1 ISC，V8 另查。tushare 1.4.30、baostock 0.9.4、Jinja2 3.1.6 标 BSD。numpy 2.5.5 声明 BSD-3-Clause、0BSD、MIT、Zlib、CC0-1.0 的组合 |
| 未确定 | pytdx 1.72 与 longbridge 4.5.0 本机包元数据无明确许可证。[Longbridge 仓库](https://github.com/longbridge/openapi)有 MIT 与 Apache 声明，需锁具体制品。Linux 旧 Python 的条件版本 0.2.74 未装未验。不能据此认定可再分发 |

其他开源参考中，[OpenBB Fetcher](https://github.com/OpenBB-finance/OpenBB/blob/develop/openbb_platform/core/openbb_core/provider/abstract/fetcher.py)的参数转换、提取和响应转换可借，[所查 develop 许可](https://github.com/OpenBB-finance/OpenBB/blob/develop/LICENSE)为 Apache-2.0。不能把分支许可推及全部插件、历史发行包和每一家数据商。这里不引入整个生态。

## MarketIntelligenceTerminal 的边界

T 的 Java 路径相对 `backend/src/main/java/local/terminal`。它是独立的本机产品。其 AGENTS 和现有设计要求本机隔离、不交易、缺失不作零。根目录未见公开 LICENSE，不能默认获准复制或再分发。以下为独立设计参考，未启动服务、未调用网关、未读私人工作区或改其仓库。

| 实现与测试 | 可以借的部分与限制 |
| --- | --- |
| `data/Catalog.java:56–102,246`、`data/CatalogPostgresTest.java:34–90` | published、received、replaced、许可、来源选择与回放。L 还须分公众当时可知与本机当时实际见过、日期精度及逐读者用途 |
| `data/FilingsStatements.java:17–112`、`docs/filings.md:5–22`，PDFBox 3.0.8 | 借原件定位、表头和单位、失败拒绝、历史请求不触发今天的补抓。PDF 成功样本不代表所有公司、行业、扫描版和附注 |
| `data/IsolatedQuarters.java:19–32,75–168`、`IsolatedQuartersTest.java:33–102` | 优先移植的判据。仅流量可减，报表分类体系、范围、币种、单位、起点、comparabilityId 和重述版本守卫，披露与接收双时间检查。更正后无法证明可比就拒算。相同来源也可能换口径 |
| `data/HithinkWire.java:65–85`、`HithinkMapping.java:99–134`、`HithinkProtocolTest.java` | 借协议包络、字段和单位映射的反例，仍以厂商当前契约和原报核准。T 的成功访问、历史限制和许可不能作为 L 的凭据或 entitlement |
| `assistant/ResearchTools.java:103–144`、`ResearchRuns.java:57–73,101`、`assistant/EvidenceTest.java:23–83` | local_only 重新构造最少出站回执，核本地研究关系而不带笔记正文，两个模型传输与展示分离。比字符串删敏更可靠。L 还需覆盖记忆、重试、附件、分享和历史子路径 |
| `studio/ThesisMapper.java:8–39`、`LocalReview.java:26–61`、`LocalReviewTest.java:14–22` | 借版本索引、并发写保护、审阅引用和预览数不能当覆盖数。L 以 owner、授权代次、来源与消息关联替代 workspace 专用流程 |
| `analytics/Finance.java:43–62,69–146`、`FinanceTest.java:20–50` | 借 ETF 份额与净值分解、概率缺失拒绝、永续值和反向求解断言。其增长简化不代替逐年 FCFF 和稀释桥。债券、期权、交易终端布局不因此进入产品范围 |

T 为 Java 21、Boot 3.5.14，使用 Jackson 2 生态，不能将 Web、数据库访问与模型层原样拼进 L。已有指标的行为金样比跨项目服务依赖更有价值。只有日后证明同一受权数据供两个应用使用有实质收益且授权允许，才讨论版本化只读交换。若引入交换也不共享连接密钥、原始持仓、记忆或任务执行权。

## 本次复核了什么

- L 按 [校验脚本 57 行起](../../scripts/test-connector-flash.py#L57) 的字段约定只读检查 [六份历史样本](../connector/selection/turns/)，21 份计算数值符合预期，含 27 个 DCF 格。既有线上记录的综合评价为 20/21，其中一题额外读取。来源见[原记录](../connector/financial-analysis.md#验收)。这是静态样本复算，未重新运行在线模型或证明今天的行情稳定性。
- D `tests/test_backtest_engine.py` 有 29 个测试方法。此前通过记录与本次计数分开。静态核对 `tests/fixtures/agent_trajectory` 的 positive、negative、retry 三个样本，按调用、重复、重试、失败计分别为 (4,0,0,0)、(4,1,0,1)、(4,2,1,1)。未运行真实 Agent 或以此推断有效收益。
- 原研究还独立验算了[公开报表原行](data.md#三份可推翻错误实现的实例)、合成双时间截点和[估值与组合样本](acceptance.md)。界面研究实看的是公开参考站点，LinkMind 目标功能的 Computer Use 证据仍待实现后采集。所有尚未有真实端到端证据的功能按未验收处理。
- 2026-12-23 独立审查实际执行 `python3 -B scripts/test-connector-flash.py FlashScoring.test_financial_receipts_match_independent_calculations`，该项通过并遍历上述 6 份轨迹。另执行 `python3 -B scripts/test-connector-flash.py`，整份离线脚本 9/9 通过（包含前一项）。另以有理数正向和倒推复算三组五年估值及四轮基准，结果一致。原巨潮链接在本次工具中不可读，改核深交所同份公告；腾讯采用发行人 PDF。未复跑历史在线评分、未调用证券账户、未执行数据库或浏览器集成测试。
