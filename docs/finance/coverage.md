# 第四轮 Mac 验收覆盖明细

2026-12-24 · [候选结论与复现](verification.md) · [验收契约](acceptance.md)

下表按产品代码 `d6382e4` 的独立实机记录号分组。每条只出现一次。“通过”仅指该条达到要求。“部分”表示已操作但缺指定证据或变体。“未运行”表示该条未从实机入口执行。共 21 条通过、36 条部分、30 条未运行。自动测试只支持相应局部性质，不能把记录升级为实机通过。

## 证据范围

- 普通测试来自候选 Maven 构建。表中以类名定位，可在 `backend/src/test/java` 检索。表内“组件回放”指 `frontend/src/results/replay.mjs` 中已有用例，仅供追溯，未用其替代本轮产品入口。
- 单独临时 PostgreSQL 全部通过的 76 项分布为启动与升级 `FinancialStartupDatabaseTest` 2、`WorkMigrationDatabaseTest` 1，材料与来源 `SourceDispatchDatabaseTest` 6、`PrivateObservationDatabaseTest` 1、`PrivateInputDatabaseTest` 14、`SourceDatabaseTest` 8，计算与证据 `FinancialAnalysisDatabaseTest` 2、`EvidenceProjectionDatabaseTest` 4，结果与通知 `ResultBindingsDatabaseTest` 22、`ResultHttpTest` 1、`NoticeAuthorizationDatabaseTest` 15。
- 另在同一代码单独通过 `ResearchDatabaseTest` 的订正方法，见[版本说明](verification.md#如何判断财报订正是否关联)。`PortfolioQuotesDatabaseTest`、`PortfolioResultsDatabaseTest`、`ResearchFilingDatabaseTest`、`WorkEntryDatabaseTest`、`WorkObservationDatabaseTest` 等有条件用例不计入上述实测。验收契约单列的 `InputGuardDatabaseTest` 也未在该批签收。
- 本轮无头 Chrome 正常登录回放包含图标、焦点、研究存读、估值、年度图、字号和模拟触控。明确标有旧版本号的观察只作历史参照。实机界面证据、程序自动测试和独立数值复算分别记录。

## 对话、财务、估值和研究

| 记录号 | 实机 | 证据和缺口 |
| --- | --- | --- |
| C1-01 | 部分 | 可见排队和普通文字终态，未逐段确认流式增量。无头回放覆盖 Markdown 终态。 |
| C2-01、C2-02 | 未运行 | 缺前收价有值和缺值的连续行情问答。可对照 `MarketRowsTest` 的行情字段检查。 |
| C3-01 | 部分 | 短答和年度图可上滚，缺长答流式阅读、文字选区引用的完整过程。 |
| F1-01 | 部分 | 单季计算和独立原表证据均有观察。单季弹窗只解释相减规则，未同时列出原值，也未追问客户是否违约。参照 `EvidenceProjectionDatabaseTest`。 |
| F2-01 | 通过 | 原件和同口径订正均由原生选择器导入，单季分别为 4 万和 3 万。仅签收这两次计算。 |
| F2-02、F2-03、F2-04、F2-05 | 未运行 | 范围变化、缺上季、非相邻累计和时点数等反例未走实机。`CalculationsTest` 覆盖相邻期间、口径、存量与流量边界，订正专项另见版本说明。 |
| F3-01 | 未运行 | 转亏、非正基期、预付与所有者收益的连问未走。可对照 `CalculationsTest` 的同比、现金转化与预付结转测试。 |
| F4-01、F4-02、F4-03 | 未运行 | 银行、拆股及存托比、分段收益未走。可对照 `ValuationTest`、`PortfolioPerformanceTest`。 |
| V1-01 | 部分 | 正向估值已核，缺反求折现率的问答。`ValuationTest` 含反求区间和报价桥接检查。 |
| V2-01 | 部分 | 三情景与股权桥独立复算，未逐项从界面打开公式。参照 `ValuationDcfTest`、`ValuationTest`。 |
| V3-01 | 部分 | 逐格现金流、焦点和可访问文本已核，先前缺逐年依据的问题已修复。键盘试过 1 基点，100 基点用手输，缺完整键盘步进及读屏实听。 |
| V4-01、V4-02、V4-04、V4-06 | 通过 | 已执行的估值无效输入与局部缺项按预期呈现。可对照 `ValuationTest`、`CalculationProjectionTest`。 |
| V4-03、V4-05 | 未运行 | 稳态末年为负、仅缺股数未单独走实机。可对照 `ValuationTest` 的收敛与桥接限制。 |
| G1-01、G1-02 | 通过 | 五年差额图、缺失年份、切期与来源回查。另有 `LegacyProjectionTest` 及无头切期回放。 |
| G2-01 | 部分 | Y 的两次文字假设并列可读，缺两份原件的版本关系。 |
| R1-01 | 部分 | 已从草稿显式保存并重开，未从自由探索转入建档。参照 `ResearchRequestTest`。 |
| R2-01 | 未运行 | 指定两年修订和并购情景未走。参照 `ResearchMethodTest`、`ResearchReviewTest`。同档案财报订正专项只验证修订机制。 |

## 组合、异常状态和输出

| 记录号 | 实机 | 证据和缺口 |
| --- | --- | --- |
| P0-01 | 通过 | 原生选择匿名组合、本机校验、确认并带入。 |
| P0-02、P0-03 | 未运行 | 缺单位与重复行样本未走实机。可对照 `PrivateImportTest`、`PrivateInputDatabaseTest`。 |
| P0-04、P0-05 | 部分 | 有确认界面，未逐项列出报价乘数，冻结、写入和只读次数未独立计量。参照 `PrivateInputDatabaseTest`。 |
| P1-01 | 部分 | 桌面全过程金额状态未签收，保留原记录缺口。 |
| P1-02、P1-03 | 通过 | 初始组合比例、基准时点和该组正常呈现。参照 `PortfolioProjectionTest`。 |
| P2-01、P2-02、P2-03 | 部分 | 港股模拟和固定汇率复算正确，缺模拟仍活动时的 B1 输入。参照 `PortfolioScenarioTest`。 |
| P3-01、P3-02、P3-03 | 通过 | 结束后恢复 B0，查看历史并刷新对话，桌面和窄屏均走通。 |
| P4-01、P4-02、P4-03 | 部分 | 手动选择 B1 报价和汇率完成重算，未证实外部报价取得、延迟和真实时效。参照 `PortfolioScenarioTest`、`MarketRowsTest`。 |
| P5-01、P5-02、P5-03 | 部分 | 有预览、取消及 B1 同值回车。缺精确拖到 5%、预览导出、B0 重复提交和重复结束。参照 `ResultBindingsDatabaseTest` 的版本、回执检查。 |
| P6-01、P6-02 | 未运行 | 模拟中刷新未作选择或保留原模拟的分支未走。参照 `PortfolioScenarioTest`。 |
| P6-03、P6-04 | 部分 | 先结束再刷新及重算。缺活动中选择新基准的分支，参照 `PortfolioScenarioTest`、`ResultBindingsDatabaseTest`。 |
| P7a-01 | 部分 | B1 数值框已操作，缺 B0 自然语言汇率问句。参照 `PortfolioScenarioTest` 的汇率方向检查。 |
| L1-01 | 部分 | 看到正常排队和完成，未安排慢响应、停止及恢复。回执恢复可对照 `ResultBindingsDatabaseTest`。 |
| L2-01、L2-02、L2-03、L2-04、L2-05 | 未运行 | 空行情、缺汇率、单项缺价、时效未知、刷新恢复未逐例走实机。可对照 `PortfolioProjectionTest`、`PortfolioScenarioTest`、`MarketRowsTest`。 |
| L3-01 | 未运行 | 正常入口无图包失败样本，组件回放含图形降级用例。 |
| E1-01 | 部分 | 本轮仅授权本机保存，导出条件未完整核实。 |
| E1-02、E1-03、E1-04 | 未运行 | 组合副本和导出分支未签收。未以其他权限检查替代。 |
| E2-01、E2-02 | 部分 | 输出和原生打印仍未完整核验，保留原记录缺口。 |
| E2-03 | 通过 | 仅沿用本条已判通过的范围，未扩大到原生打印。 |

## 兼容性、可访问性与性能

| 记录号 | 实机 | 证据和缺口 |
| --- | --- | --- |
| U1-01、U1-02、U1-03、U1-04、U1-05 | 通过 | 已查桌面、断点及窄屏布局。自动回放另查 320、390、760、761、1440 等宽度和 805、806 高度边界。 |
| U1-06 | 部分 | 200% 原生缩放仅在 `586f513` 有记录。本轮验证正文放大到 22 px。 |
| U2-01、U2-02 | 部分 | 浅、深色实测和自动图标对比回放已做，未交叉覆盖所有业务状态。 |
| U2-03 | 部分 | 个别元素框宽小于 44 px，尚未量明扩展命中区和所有线条对比度。 |
| U2-04 | 未运行 | 未在系统减少动效设置下独立走查。 |
| U2-05 | 通过 | 该条主题及阅读检查通过。 |
| U3-01 | 部分 | 已检验切期 Tab 顺序、关闭弹窗恢复焦点，缺所有分支从输入框起全键盘走通。 |
| U3-02 | 通过 | 已覆盖本条键盘导航和焦点检查。 |
| U3-03 | 未运行 | 读屏实听缺失。可访问文本和模拟触控均不能证明真实辅助设备体验。 |
| U4-01、U4-02、U4-03 | 部分 | 有文字、表格与图形观察，缺同题三种表达的独立盲评。 |
| U5-01、U5-02 | 未运行 | 缺受控冷、热加载各 30 次及 p50、p95。 |
| U5-03 | 部分 | 23 次输入、21 次工具提议仅是合成模型流程计数。包增量、监听回收、调用费用、供应商与真实模型速度未核。 |

以上仅覆盖独立 Mac 清单。完整的[集成验收](acceptance.md#完整集成验收)还包括市场数据权利、来源和真实时效、长期任务、外部渠道等独立条件。
