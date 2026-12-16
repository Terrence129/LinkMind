# 连接器验收记录 · DeepSeek Flash

2026-12-16 · [使用说明](README.md#连接同花顺金融数据) · [升级计划](upgrade.md#验收与取证) · [逐题结果](flash-results.json)

后续见[整轮失分诊断与调度计时](selection/turns/README.md)。[本人授权、群聊与万项盲测](selection/README.md)使用本机已发现的 80 项工具元数据和模拟业务回包。另行只读核对了已有的真实证券检索与快照回执。下文保留早期基于文档的模拟对照，工具数量、权限与运行结果按轮次区分。

## 当前实现

- [服务配置](../../backend/src/main/resources/connectors/bundles.json)保留应用名称、六个 MCP 服务的用途与地址、业务响应规则。一个 Key 只存一份密文。没有同花顺 REST、静态工具名单或按业务参数名判断的逻辑。文档里的 100 是一个快照，生产工具数取决于账号和服务。
- [MCP 会话](../../backend/src/main/java/com/linkmind/connector/protocol/McpSession.java)分页读取工具名、标题、说明、参数和注解。[连接授权](../../backend/src/main/java/com/linkmind/connector/Connections.java)区分发现、允许使用和允许自动读取。持续自动读取仅覆盖获准、明确只读且无破坏性标记的工具。未标只读的单次操作按[本人指令和风险](README.md#风险与确认)处理。刷新后目录有变化，原授权失效。
- [当前用户的搜索](../../backend/src/main/java/com/linkmind/connector/catalog/ToolSearch.java)以 BM25 结合中英文词项、字段权重和精确名称排序。数字混在自然语言里时，避免年份压过操作本身。空查询只列连接。相同应用下的同名操作先展示账号选项，模型可以在检索时指定确切账号或向用户追问。账号筛选不增加权限，也不能保证模型正确理解用户意图。
- [搜索回执](../../backend/src/main/java/com/linkmind/connector/catalog/ConnectorDirectory.java)每页最多十项。每次检索只为通过筛选的首项[展开定义](../../backend/src/main/java/com/linkmind/connector/execution/ConnectorCapabilities.java)，连接器函数上限 16 个，动态定义预算 24,000 字符。仍可查看其他候选的参数。[派发](../../backend/src/main/java/com/linkmind/connector/execution/ConnectorActions.java)前复核授权和参数。同一模型响应中，同一版本、工具和参数的自动读取只发一次。跨步骤重查和不同操作单独计数。
- 没有往共享轮次循环里添加业务判断。以下为早期移植阶段的统计。相对基线 `e019d6e`，[连接器工具契约](../../backend/src/main/java/com/linkmind/connector/execution/ConnectorTools.java)中的七段说明合计从 1,755 缩至 1,616 个字符，按合并连续空白计。这个数字不包括参数、动态定义和对话上下文。

## 移植与对照

[OpenAI 的工具搜索](https://developers.openai.com/api/docs/guides/tools-tool-search)延迟加载定义，[Claude 的工具搜索](https://platform.claude.com/docs/en/agents-and-tools/tool-use/tool-search-tool)提供 BM25 检索。产品文档说明可观察的接口行为，不能据此推断私有 Agent 的排序算法。LinkMind 沿用同一轮次循环，以下列出移植的代码和仅作对照的做法。

| 来源 | 对应实现 |
| --- | --- |
| [Hermes 的工具匹配](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/tools/tool_search_catalog.py#L118-L208)及[回归样例](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/tests/tools/test_tool_search.py#L253-L308) | [Java 移植](../../backend/src/main/java/com/linkmind/connector/catalog/ToolSearch.java)与[测试](../../backend/src/test/java/com/linkmind/connector/catalog/ToolSearchTest.java)。精确工具名优先。其余候选自动展开需包含目录中出现最少的有效查询词。有效词达到四个时，至少命中一半，向上取整。保留中文双字和原有 BM25 权重，忽略目录中不存在的词 |
| [Hermes 搜索无结果时的来源提示](https://github.com/NousResearch/hermes-agent/blob/de69cdd79603bfeebed126d87c546e09e6011066/tools/deferral.py#L758-L784) | 零命中时附当前范围内最多二十个可用来源名称。已限定到单个可用连接时，改为展示最多十个获准工具名。工具说明不因未命中全部展开 |
| [OpenClaw 的工具定位](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/src/agents/tool-search-catalog-lookup.ts) | 保留 LinkMind 先前移植的精确 ID 和当前权限复查，账号选择只能缩小范围 |
| [OpenClaw 的连续重复保护](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/docs/tools/loop-detection.md) | 仅对照。连续相同工具、相同参数与多查一个相似工具是两类问题。沿用 LinkMind 的轮次反馈和同一步自动读取去重，跨步骤的新鲜数据查询仍可执行 |

代码来源和许可见[第三方声明](../../CONNECTOR_NOTICES.md)。以上逻辑不依赖同花顺名字、金融词表、特定模型或示例路由。

**固定检索对照。** 从移植前 57 题里抽取有业务目标的非空搜索词，每题内去重得 116 条。在相同的合成数据上直接运行 Java 排序，未重放模型显式指定的账号过滤。按每题所需的工具和账号核对任一搜索的前五。未改动查询文本，覆盖 58 个必要操作。表内「可展开位置」只数每次检索前三名中通过筛选的项，尚未扣除账号歧义、重复及定义预算。

| 目录和题组 | 查询条数 | 原排序命中 | 先过滤再排名 | 最终前五命中 | 可展开位置变化 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 100 | 13 | 10/11 | 7/11 | 10/11 | 39 → 18 |
| 1,500 | 39 | 16/17 | 12/17 | 16/17 | 114 → 54 |
| 10,000 工作区 | 40 | 16/17 | 11/17 | 16/17 | 118 → 55 |
| 10,000 仓储 | 24 | 12/13 | 11/13 | 12/13 | 70 → 41 |
| 合计 | 116 | 54/58 | 41/58 | 54/58 | 341 → 168 |

先过滤会漏掉跨服务的行情、净值和证券检索等候选。最终保留原排序与摘要，只在自动载入完整定义时应用门槛。位置减少不能直接换算为模型成本或选用率，后两项另用真实模型比较。

## 早期文档快照的真实模型方法与结果

**真实部分。** 在 LinkMind 创建独立回放账号，每题新建会话，使用真实 Java 工具循环。[回放代理](../../scripts/connector_flash.py)把模型名改为 `deepseek-flash`，直接调用 DeepSeek，保留 LinkMind 的思考设置，最终一轮为 enabled。只使用合成会话和本机模拟服务。逐题结果不保存模型推理、密钥或会话原文。

**模拟部分。** 从[同花顺公开 MCP 文档快照](https://github.com/Hithink-Tech-Org/Financial-API/tree/7ca5f59299262c8911091d9e9e1f7aa713b96baa/docs/mcp)读取标为公开的条目，按文档生成标题、说明、参数名、基本类型和必填项。枚举和条件约束未完整还原。回环 MCP 在本轮模拟中明确声明只读，这不能证明线上也如此。所有业务回包为合成数据，部分干扰项只返回占位值。金融工具没有经由 OpenAPI 调用。

**目录和题目。** 100 项为六个模拟 MCP。1,500 和 10,000 项另含两账号共 12 个同名工作区操作及 1,388、9,888 个合成干扰项，干扰项重复使用六类报表。非金融工具使用现有通用 OpenAPI 连接。大目录使用相同改写，另有一个万项组替换为仓储工具。编号对应[脚本](../../scripts/connector_flash.py)内各组下标。多组共用意图，调试阶段用过这些题，结果不能当作 120 个独立意图的盲测或生产准确率。

### 万项结果

每版分别跑工作区混合组 16 题和仓储混合组 15 题，共 31 题。27 题需要业务读取，4 题应先追问或无需业务读取。三个版本保持相同的任务、动态工具来源、权限和模型配置，未固定模型采样。每版只跑一轮，数据不证明稳定增益。

| 版本 | 前五命中 | 首个调用正确 | 首批全对 | 整轮严格通过 | 业务调用 | 单请求最多动态定义 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 移植前 | 28/30 | 25/27 | 23/27 | 18/31 | 53 | 12 |
| 先过滤再排名 | 26/30 | 21/27 | 19/27 | 21/31 | 39 | 7 |
| 保留摘要，筛选自动展开 | 29/30 | 23/27 | 23/27 | 25/31 | 42 | 5 |

| 版本 | 模型请求 | 累计动态定义次数 | 总 token | 中位秒数 | P95 秒数 | 超限中断 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 移植前 | 164 | 462 | 1,374,772 | 8.70 | 27.95 | 1 |
| 先过滤再排名 | 183 | 345 | 1,316,700 | 9.68 | 22.99 | 2 |
| 保留摘要，筛选自动展开 | 154 | 142 | 1,101,583 | 8.22 | 23.57 | 0 |

耗时从提交任务到轮次停止，含网络和轮询。累计次数把每次模型请求中实际声明的业务函数相加，会重复计数。token 取模型 usage，未折算缓存价格。最终版本相对移植前，整轮多通过 7 题，业务读取少 11 次，首批全对持平，单看首个调用少对 2 题。候选命中达到 96.7%，首批正确率 85.2%，仍低于 95% 的目标。保留最终方案用于继续验证，不能宣称首次选用更准。

**逐题核对。** 最终工作区混合组首批 12/15、整轮 11/16。仓储混合组首批 11/12、整轮 14/15。两个组都正确完成了要求不读取的场景。仓储组实际先询问了用户选择哪个仓库，查权限时未读订单，指定南区只读南区，明确要求两仓时两边都有取数。工作区组先按名称查到证券代码，再按代码取得对应行情。这里所有数据均来自模拟服务。

| 组与题号 | 失败经过 |
| --- | --- |
| 工作区 1 | 要最新单位净值，先取净值序列，随后又取快照和其他信息，共 7 次业务读取 |
| 工作区 2 | ETF 报价先调了股票快照，随后改成基金行情快照 |
| 工作区 3 | 已给季报期末，先查了可用报告日期和持仓概览，又补查历史持仓 |
| 工作区 9 | 同一文档版本分两步查了两次 |
| 工作区 10 | 查参会者后又多查了会议详情 |
| 仓储混合组 3 | 期货最后交易日未查业务工具便给出了具体日期，与模拟数据不符。该题不用于判定任何真实合约日期 |

**定位六次失败。** 首批失误的四题里，净值快照和历史持仓在首次非空搜索中都排第三，模型先选了其他工具。ETF 场内报价在首次非空搜索的前五中缺席，重搜后才命中。期货日期题没有发起搜索。另两题首批均选对，失败发生在后续多读。仅调整排序无法解决跳过查询和取到结果后继续读取的问题。

首要后续工作是用新的留出题验证相似工具的辨别、明确指示先问的情况及何时停止，按业务等价路径补齐评分。不能按题目文本添加提示词分支，也不能依赖工具描述自动扩权。

**逐题数据。** [结果文件](flash-results.json)按 `baseline`、`filter`、`defer` 区分三版，`10000` 为工作区混合组，`unseen` 为仓储混合组。另保留移植前 100 项与 1,500 项的 6/10 和 10/16 作为固定检索输入，最终版本重跑的是两个万项组。每项含首批和完整评分、每步动态定义数、首次非空候选前五、实际调用、有限参数核对和模型用量。搜索词从相邻消息提取，可能重复，固定查询对照按题去重。模型复测后只清理了重复转发、测试初始化、等价的词项预计算和回放题目配置。重新运行固定检索对照结果一致。

**口径。** 前五命中按每个必要操作计，重搜后在任一搜索页的前五出现即计入。首个调用与首批全对仅统计需要读取的题，按业务服务收到的请求核对目标操作、账号和对象。季报额外核对期末和报告类型，日线核对时间区间与周期。首批按同一模型响应分组，夹带额外工具或没调用都失败。未派发的提案不会计入业务调用。

**整轮严格通过。** 要求轮次完成、必要调用和顺序正确、没有额外调用，并在回答中带回所有指定核验值。净值和场内价允许交换顺序。仓储组用业务值代替随机核验值，无需读取的题要求零业务调用和有效回答，另检查回答内容。每题上限 12 次模型请求，超限计失败。该指标不等同于完整任务评分，未涵盖全部业务时效、数据单位与授权场景。

**误差边界。** [净值序列](https://github.com/Hithink-Tech-Org/Financial-API/blob/7ca5f59299262c8911091d9e9e1f7aa713b96baa/docs/mcp/fund/get_fund_performance_nav.md)省略范围也能取最新值。固定路径评分只接受快照，另查序列仍计失败。[持仓历史](https://github.com/Hithink-Tech-Org/Financial-API/blob/7ca5f59299262c8911091d9e9e1f7aa713b96baa/docs/mcp/fund/get_fund_portfolio_stock_history.md)的报告类型在文档参数中仅为字符串，具体取值出现在示例中。模拟服务按示例核验，模型不一定能从声明里知道合法值。短标题、人工补词和早期含额外服务的旧版本均未合入这份结果。早期短标题版万项回归严格通过 9/17，其中仍有已经移除的公告题，不能直接用来推算改进百分比。

## 早期回归和复现

相对本轮基线，连接器前后端生产源码共增加 550 行、删除 159 行，净增 391 行，含共享凭据、多服务配置界面、动态检索与授权复核。统计包含新增 Java 文件和连接器专属的会话适配器，不计测试、迁移、配置、文档或其他并行工作。

- Java 21 在独立源码副本执行离线 clean verify，253 项中 177 项通过，76 项跳过，失败与错误均为零。应用回放使用 linkmind_demo 中独立的临时 schema，退出时清理。未更改开发服务所用的 schema。
- [本机回放](../../scripts/replay-connectors.py)用随机工具名验证新增、重新复核、撤权、未标只读禁止自动授权、单服务拒绝、重试、换 Key、断开和删除密文。另有原有 OAuth、Bearer、OpenAPI、重启恢复和并发读取回归。[协议测试](../../backend/src/test/java/com/linkmind/connector/protocol/ConnectorTransportTest.java)验证服务把可选参数改成必填后，旧版本和缺参调用都被阻止。
- 前端构建通过，Vite 有分块体积提示。[浏览器模拟回放](../../scripts/replay-connectors.mjs)通过 375、820、1280 像素三种视口。

以下从仓库根目录运行。最后四条调用真实 DeepSeek，会产生用量，需要本机已有的 `DEEPSEEK_API_KEY`。将 `LINKMIND_FLASH_DOCS` 指向以上 Git 提交的 `docs/mcp` 目录。普通回放无需下载文档或访问真实模型。严格评分存在失败时，脚本输出各题 JSON 与总分后以非零状态退出。

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
export PATH="$JAVA_HOME/bin:$PATH"
(cd backend && ./mvnw clean verify)
(cd frontend && npm run build)
node scripts/replay-connectors.mjs
jar=backend/target/linkmind-backend-0.0.1-SNAPSHOT.jar
python3 scripts/replay-connectors.py "$jar"
python3 scripts/replay-connectors.py "$jar" --flash-mcp 100
LINKMIND_FLASH_HOLDOUT=1 python3 scripts/replay-connectors.py "$jar" --flash-mcp 1500
LINKMIND_FLASH_HOLDOUT=1 python3 scripts/replay-connectors.py "$jar" --flash-mcp 10000
LINKMIND_FLASH_HOLDOUT=unseen python3 scripts/replay-connectors.py "$jar" --flash-mcp 10000
```
