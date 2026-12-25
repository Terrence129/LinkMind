# 对话中的生成式界面

> 「给我看组合，金额藏起来。要是只有港股涨 10% 呢？」

2026-12-23 · [Web 基准](README.md) · [研究场景](../finance/README.md) · [工程接口](../finance/architecture.md) · [实机验收](../finance/acceptance.md#实机-computer-use)

**已定体验。** 私人助手与普通聊天共用回复界面。问题决定呈现形式。一次回答可以是一句话、一个可展开的数表，也可以是一件按当下数据和用户问题组合出来的小工具。所有交互留在原回复，返回输入框能自然说「结束刚才那个假设」。没有股票页、模式键和预先铺满的仪表板。本页给出通用的生成式界面设计，金融是对准确性和隐私要求较高的使用方。

**状态。** 下列契约已按独立审查修订，待实现。已查证的是基线源码、上游文档和下述公开示例观察。没有启动 LinkMind，也没有为未实现的组件宣称通过验收。

[取舍](#选哪一种生成方式) · [参考与实看](#哪些设计值得采用) · [视觉与交互](#一条回复应该是什么样) · [消息协议](#怎样接入现有消息) · [生成契约](#模型能组合什么) · [交互状态](#谁负责复算与恢复) · [隐私](#哪些信息永远不能离开边界)

## 选哪一种生成方式

**建议采用小型声明式组件目录、受限的图形语法、服务端结果投影和静态降级。** 模型按问题挑字段、比较、图形关系、控件、排列和需要解释的判断。前端把请求编译到本地 React 组件和可替换图形库。后端绑定获准结果、公式、输入域、来源和动作。用户可把已有的两个指标改成同轴差额图，再加时间窗和一个可调假设，不需要等工程师增加「某企业估值页」。模型没有权力添加一个事实、执行回调或启用外发。

[OpenAI 的公开交互示例](https://openai.com/index/new-ways-to-learn-math-and-science-in-chatgpt/)、[Intelligent UI 介绍](https://openai.com/index/gpt-6-for-everyone/)和[数据分析说明](https://help.openai.com/en/articles/8437071-data-analysis-with-chatgpt)说明了可观察的产品价值，即按问题组合文字、图像或交互，动一项就能看见影响。Intelligent UI 已公开原生可流式组件库与编译器的思路，未据此推断 ChatGPT Visualize 的具体安全协议或执行环境。LinkMind 应复现这种低摩擦探索能力，独立选择实现。

| 方案 | 优点 | 失败条件与决定 |
| --- | --- | --- |
| 文本、语义表、静态图 | 轻、易引用、易读屏，适合快问、导出、无脚本客户端 | 探索需要反复发问。作为所有结果的同源底稿。静态图由可信渲染器从许可投影生成，缺图不丢结论 |
| 每个工具固定返回一个 React 页面 | 成熟表单的可预测性高，便于验收 | 假设组合爆炸，跨工具和新模型没有空间。只固定数字输入、图例、来源、复位等交互原语 |
| 组件树加绑定数据 | 可按任务重组，主题、可访问性、网络和执行权集中 | 目录过大会耗上下文，目录太少表达不清。按需暴露能力，优先借 A2UI 和 json-render 的设计，不同时引入两套状态机 |
| 直接生成完整 Vega 规格、SVG 或任意 HTML | 表达范围大、静态分享方便 | 规格也可能有远程数据、链接、表达式和事件。只接纳自有语法中的枚举与受权列，编译到已审核库调用。阻止外部资源和任意标记 |
| 生成代码放隔离进程或沙箱 iframe | 对新的教学模拟、罕见图形可能更有表现力 | 沙箱处理不了错误数字和传播授权，仍有通信、资源和供应链代价。本设计不执行模型代码。只有另行审查可信预编译扩展时才考虑隔离域、无凭据、断网、严格 CSP、消息校验、CPU/内存上限及终止机制。[MDN 沙箱](https://developer.mozilla.org/en-US/docs/Web/HTTP/Reference/Headers/Content-Security-Policy/sandbox) |
| 现成聊天 SDK 或 MCP 应用内嵌 | 已有工具状态和 UI 绑定范式，可用于外部宿主 | LinkMind 已有 Java Runtime、SSE、消息历史和身份。吸收 [AI SDK UI](https://ai-sdk.dev/docs/ai-sdk-ui/generative-user-interfaces) 的工具状态呈现和 [OpenAI Apps UI](https://developers.openai.com/apps-sdk/build/chatgpt-ui/) 的数据分面思想，无需替换聊天栈或信任任意 MCP 返回的网页 |

**选择证据。** 换强模型时可以让它更好地选最有用的交互、主动质疑比较口径和省去不需要的控件。若新场景只用现有图元就能表达，不加业务组件。连续出现无法表达的图形关系时，先用回放证明相对表格的理解收益，再扩目录及静态对等输出。第二个真实宿主需要跨端互操作时重评完整 A2UI 协议。不能为远期设想把业务模型、授权和聊天循环交给 UI 框架。

## 哪些设计值得采用

2026-12-23 用 Computer Use 在浏览器观察上游在线样例，查看截图与可访问树。以下注明观察范围。示例网站会变动，链接和控件路径用于复核，未复制图片素材。项目内已有 FreeHand 本地基线只核源码。远程分支链接按核查日记录，采纳代码前固定确切提交并复查许可证、字体、数据和传递依赖。

| 参考、页面与实现 | 实际看到的效果或源码依据 | 复用与反例 |
| --- | --- | --- |
| [FreeHand 本地原版](../../../reference/frontend/FreeHand/src/freehand/web/app.css) `a60d2bf`，约 264、531、814 行，MIT，见 [LinkMind 署名](../../frontend/LICENSE.FreeHand) | 对话与输入共享 760px 阅读宽度，窄屏重排。LinkMind [styles.css](../../frontend/src/styles.css) 1–38 已有字号、底色、细线、字色、动效与强调色 | 直接沿用工作区和主题。生成物适配消息容器，不能重新套导航、Logo 或一张深色终端皮肤 |
| [shadcn/ui Area Chart Interactive](https://ui.shadcn.com/view/new-york-v4/chart-area-interactive) 与[页面](https://ui.shadcn.com/charts/area)，[组件 152–174、245–252 行](https://github.com/shadcn-ui/ui/blob/main/apps/v4/registry/new-york-v4/charts/chart-area-interactive.tsx#L152)，[MIT](https://github.com/shadcn-ui/ui/blob/main/LICENSE.md)，[Recharts MIT](https://github.com/recharts/recharts/blob/main/LICENSE) | 1280 桌面页内约 1185px 画布，标题和右侧筛选器、淡横线、蓝色分层与底部图例很克制。单独在 760px 选 Last 7 days 后横轴变到六月下旬，副标题仍是三个月。390px 时选择器消失，源码有 `hidden … sm:flex`。观察到重绘中有网格先于曲线出现的帧 | 借标题和选择器的对齐、紧凑提示。窄屏让控件换行，期间文案从状态派生。堆叠只用于可加总结构，估值情景不堆叠、不平滑造峰。其 [ChartStyle](https://github.com/shadcn-ui/ui/blob/main/apps/v4/registry/new-york-v4/ui/chart.tsx#L87) 注入样式的输入必须受信，不能接模型字符串。不整体引入 Tailwind 或组件栈 |
| [Observable Plot Difference](https://observablehq.com/plot/marks/difference) 与[交互例子](https://observablehq.com/plot/features/interactions)，页面版本 0.6.19，[difference.js](https://github.com/observablehq/plot/blob/main/src/marks/difference.js)、[pointer.js](https://github.com/observablehq/plot/blob/main/src/interactions/pointer.js)，[ISC](https://github.com/observablehq/plot/blob/main/LICENSE) | 实看约 609 × 354 的温度相对零线和旅客量跨年比较。解释句中的色标与图内差区对应，浅色轮廓仍可见。高频锯齿多时大面积填色很抢眼。文档的 crosshair 把读数放在轴边，减少遮挡 | **首选按需加载的图形候选**，用于现金差额、实际与基准、区间带。由受信适配器创建 Plot，切换数据时销毁监听。读数另有键盘和表格路径。简单比例条、敏感性矩阵直接用语义 HTML，无须图形库 |
| [Vega-Lite Overview and Detail](https://vega.github.io/vega-lite/examples/interactive_overview_detail.html)，[示例 JSON](https://github.com/vega/vega-lite/blob/main/examples/specs/interactive_overview_detail.vl.json)，[BSD-3-Clause](https://github.com/vega/vega-lite/blob/main/LICENSE) | 实看上方主图和下方缩略图共用时间方向，示例用 `vconcat` 和区间参数选时间域。两套坐标轴在约 542 × 449 内占用明显。示例外部 CSV 不能照搬 | 长历史用户主动展开后可参考联动缩放，默认五年报表直接标期末值。若复杂刷选占比上升，再对比该库与 Plot 的包体、重绘和可访问性 |
| [json-render 首页演示](https://json-render.dev/)、[聊天示例目录](https://github.com/vercel-labs/json-render/blob/main/examples/chat/README.md)、[React renderer](https://github.com/vercel-labs/json-render/blob/main/packages/react/src/renderer.tsx)、[流式协议](https://json-render.dev/docs/streaming)，[Apache-2.0](https://github.com/vercel-labs/json-render/blob/main/LICENSE) | 实看 Team Performance 演示，左侧结构与右侧 live render 同步，标题、主值和单线读起来很快。演示中的数字也能由生成内容直接给出。源码有 catalog、registry 和双向 state 绑定 | 借目录、注册表、运行时校验和局部更新。开发者双栏不进入对话。模型不能通过 patch 写数值或改绑定目标，不能开放任意状态路径 |
| [A2UI v1.0](https://a2ui.org/)、[规范 146–259 行](https://github.com/a2ui-project/a2ui/blob/main/specification/v1_0/docs/a2ui_protocol.md#L146)、[餐厅示例](https://github.com/a2ui-project/a2ui/blob/main/samples/agent/adk/restaurant_finder/agent.py)，[Apache-2.0](https://github.com/a2ui-project/a2ui/blob/main/LICENSE) | 实看首页 Weekly spend 示意，同一信息在桌面、手机、手表重排。它是展示图，不能证明真实原生端已通过验收。规范将 `createSurface / updateComponents / updateDataModel / deleteSurface` 分开 | 借布局和数据分离、稳定 ID、客户端目录。禁用整体回送数据模型的 `sendDataModel` 语义和任意 renderer function。金融数值不显示未绑定的半成品 |
| [Vercel AI SDK](https://github.com/vercel/ai/blob/main/LICENSE) Apache-2.0，[自定义流式数据](https://ai-sdk.dev/docs/ai-sdk-ui/streaming-data) | 核过协议与文档，未实跑样例。类型化部件可表达进行、失败和完成 | 借生命周期，保留 LinkMind 的序号、轮次和回放规则。无引入新 Node 服务的理由 |

[参考目录规范](../../../reference/README.md)要求按用途放在真实目录。后续如需检出，优先在仓库同级 `../reference/frontend/` 下以独立新目录只检出所需的样例、渲染器、LICENSE 和 NOTICE，在参考清单记录 URL、提交、目录、改动出处。先检查现有工作区，禁止覆盖旧克隆、复制密钥或带入构建产物。借鉴布局可以独立实现，实际派生代码保留相应声明并对 Apache 修改作标注。本轮没有克隆、安装或变更参考目录。

## 一条回复应该是什么样

**先让人看懂，再给一个有收益的动作。** 标题是结论或问题，例如「若港股涨 10%，组合约增 4.74%」。副行只放「模拟 · 汇率不变 · 基准时间 · 已隐藏金额」。下面是一条紧凑比较或一张图，再放一个能改变答案的输入和「结束模拟」。证据和方法按需展开。没有可操作变量时不显示滑块。单个涨跌幅不需要图。没有一排 KPI、巨大阴影、装饰刻度、彩色背景或自动播放。

```text
若只有港股上涨 10%，组合约增 4.74%
模拟 · 价格以基准为准 · 汇率不变 · 金额已隐藏

                    基准         模拟
港股占比            47.37%       49.75%
其他占比            52.63%       50.25%

港股价格变化       [−]  +10%  [+]     应用    结束模拟
查看口径与来源                              对比基准
```

这是合成案例的内容层级草图。实际用真表头和对齐数值。小屏去掉冗余辅助链接，主动作保留，不允许靠空格对齐。若用户只问组合影响，连占比表都可收起。来源展示有权看的快照时间和来源名称，不能暴露内部账号。

| 内容 | 默认呈现 | 操作和边界 |
| --- | --- | --- |
| 财报比较 | 两到四期优先表格，显示期间、单位、合并范围、原报或重述。更多年份按需加同尺度小图 | 点一个数看原文页表和算式。缺失用「未披露」并断线。口径变化画分界。禁用误导双轴，流量与存量分开 |
| 估值模拟 | 先显示区间、最敏感的一个变量与终值占比。展开后显示 3 × 3 敏感性表，当前格有描边和读屏文本 | 数字框和步进键与滑杆同步，用基点标注利率变化。允许选择格子反查现金流，失效组合说明原因。企业价值未做股权桥就不标每股 |
| 多情景与反证 | 实际实线、假设虚线、预测起点、直接末端标注。离散情景用点或区间而非概率云 | 可切成本、渗透率、持续年限，展示哪些变量锁定。只显示影响当前判断的差异。用户能指出某条假设错误并续聊 |
| 持仓与穿透 | 排序横条加可读比例，比较基准与情景。行业、发行人、交易币种按问题选一种 | 未知暴露独列。负头寸、杠杆和现金不能塞进 100% 圆环。净值非正停止算净占比。隐藏金额后图的像素、刻度和解释只由允许的比例生成 |

**排版提案。** 沿用 `--reading-width`、`--ink`、`--soft`、`--hair`、`--accent` 和用户字号、明暗、密度。结论随正文字号适当加重，数字等宽对齐小数和单位。图表区通常高 200–300 CSS px，标题、图、控件间距取 8/12/16px，去掉嵌套卡片。默认中性色作实绩，一种强调色作选择，线型和文字重复编码。颜色不承担涨跌的唯一语义。比较柱从零开始，截轴折线标清范围。减少小数位但保留可查看的精确来源值。

**响应与无障碍。** 依据容器宽度切换，低于约 480px 时筛选下移、数值与操作换行、缩减刻度，不丢时间与状态。表格确需横滑时局部滚动并固定行名，列表有等价入口。触屏能点选、再点取消，拖动有按钮和数字输入替代。支持 Tab、方向键、Home/End、Enter、Escape、焦点返回和减少动效。用 figure/figcaption、真表头、标注单位的原生输入、可读错误和提交后一次 polite 播报。装饰 SVG 隐藏于读屏，等价摘要与数据表始终可达。按 [WCAG 2.2](https://www.w3.org/TR/WCAG22/) 验文本对比 4.5:1、必要图形和控件 3:1，主要触控目标按 44px 设计。基线亮色 `--hair` 在白底约 1.27:1、`--faint` 约 2.56:1，均不用于关键轮廓或必要小字。`--accent` 在白底约 4.55:1，换背景及悬停态要重测。44px 是本项目主要触控目标的设计值，[WCAG 2.2 AA 2.5.8](https://www.w3.org/TR/WCAG22/#target-size-minimum)另有 24px 与间距等适用条件。

## 怎样接入现有消息

### 基线可以复用什么

- [api.ts](../../frontend/src/api.ts) 69–105 的 Message 是文本与 revision，History、TurnView 和 ToolProgress 有轮次和操作 ID。`StreamEvent` 有 message、delta、accepted、tool、reasoning、state、terminal 等，没有可执行 UI 事件。[Chat.tsx](../../frontend/src/Chat.tsx) 26–99、143–176 先读快照，按游标接 EventSource，丢重复、遇缺号重载、终态再读。后端 [ConversationController](../../backend/src/main/java/com/linkmind/conversation/ConversationController.java) 312–350 优先 Last-Event-ID。只有 RUNNING 保持流，已完成的结果需要另做可见期间复核，不新增 WebSocket。
- [ConversationHistory.java](../../backend/src/main/java/com/linkmind/conversation/session/ConversationHistory.java) 58–74、140–153、181–205 同时负责历史、轮次视图和流式工具投影。现有 `projectTools` 处理记忆与搜索，不能推定任何金融回执已安全。[ToolExecution.java](../../backend/src/main/java/com/linkmind/conversation/tool/ToolExecution.java) 97–122 和 [FinancialAnalysis.java](../../backend/src/main/java/com/linkmind/finance/FinancialAnalysis.java) 25–26 明确区分入账和当轮返回。不可从历史重放取出本就没保存的计算结果。
- [Chat.tsx](../../frontend/src/Chat.tsx) 313–333、674–710 过滤空文本，按消息渲染记忆、媒体、语音与正文，复制读 `message.text`。[WebSearch.tsx](../../frontend/src/WebSearch.tsx) 153–159 懒加载 [MessageMarkdown.tsx](../../frontend/src/MessageMarkdown.tsx) 27–43，限制链接、外图只呈替代文本，保留引用位置。[ReleaseMarkdown.tsx](../../frontend/src/ReleaseMarkdown.tsx) 20–40 的 Mermaid 与高亮仅属发布说明。聊天不能从任意代码块、URL、HTML 注释或模型自报的 ID 启动界面。
- [Session.java](../../backend/src/main/java/com/linkmind/conversation/session/Session.java) 44–59 的 revision 依赖文本，[ChatHistoryMapper](../../backend/src/main/java/com/linkmind/conversation/session/ChatHistoryMapper.java) 21–43、85–111 按历史文本和偏移引用。图和动态值放在 `data-quote-source` 容器外，不能把可变投影插入引用坐标系。图中引用用结果版和单元 ID，另验可见性。单元 ID 由投影内 dataset、row、column 三个 ID 唯一定位，后端反查该版实际依赖，不接受客户端给出的值或算式。

### 建议的最小变更

1. 模型获知有一份带类型、单位、来源与允许操作的结果。它可提呈现意图。受信业务实现用计算当轮的结果生成 `ResultRevision` 和短期可复算输入引用，再按[工程契约](../finance/architecture.md#结果与交互接口)生成展示计划。允许保留的持久数据与临时计算分开。模型无权直接签发结果、填写观测值或产生可调用 URL。
2. 普通回复维持流式。受保护的数据回答在可能接触敏感来源之前进入受信结果路径，模型只拿最少能力描述和获准的非敏感信息。金额隐藏时拒绝原始持仓进入模型与事件。工具成功只显示真实进度。金融的数字正文、表与图统一从同一授权投影构造。自由语言分析与数据摘要分开，不回显未经绑定的数字。需要保护的最终答复用结构化结论引用和服务端格式化，未经验证的模型 delta、reasoning、错误与重试参数不能先流出再遮盖。没有可靠绑定时只交付可验证的摘要和缺口。
3. 在 [TurnCompletion.java](../../backend/src/main/java/com/linkmind/conversation/turn/TurnCompletion.java) 33–68 核实未被纠正、目标仍有效、已选定最终 assistant message 后、`endTurn` 前原子挂接。业务通过通用结果接口提供计划，循环不识别金融工具。消息保留有意义且无敏感数值的概述，不能发空消息。按 `owner + conversation + turn + message + messageRevision + resultId + resultRevision` 绑定，操作 ID 仅用于追查。取消、失败、迟到、未选中提案均不挂活动控件。
4. **不增加 SSE 种类即可交付。** 沿用工具状态和终态重载。History 与 TurnView 增加可选 `results[]`，只给本次读者可见的消息定位、版本、种类、状态和到期提示。`Chat.tsx` 的 `replaceTurn` 按轮次整体替换 results，包含空集清除，历史请求和单轮重载均拒绝旧代次。消息靠近视窗才拉同源详情，详情始终带机器生成的 Markdown 摘要、语义表和可选计划。终态丢失时重读同一快照。已完成版本通过消息引用获取。不能让计划或私人数据进入通用事件日志。
5. 在 `Chat.tsx` 的 `MessageBody` 邻接位置渲染独立 `MessageResult`。先给同源摘要，再按需加载图形。图加载失败仍有数字与证据。正文复制、朗读、导出、打印、引用、搜索片段、分享预览和无图客户端都要检查各自受众。复制、打印和导出前用 `/projections` 重验本版与用途，只取获准 `copyText` 或文件。结果 Markdown 从受信模板和转义值生成，禁用 GFM 自动链接、图片及原始标记。外部原件只经已校验的出处控件显式打开。旧客户端只有安全概述。分支复制不继承临时句柄和控件写权。
6. 同会话只有被用户指定或最近明确活动的结果能被延续。下一轮携带服务器验证过的活动引用与修订。用户说「这个」而有多个候选且会改变结果时只追问一句。历史消息保留当时结论、假设标识和关闭状态。当前答复可引用同一基准创建新版本，不能回写过去的判断。无权或许可过期的历史只留合规占位。
7. `Media.tsx` 入口上传前选择[仅在本机处理](../finance/architecture.md#私密输入与读版)，避免文件先走通用上传与预览。私密内容不进入 `Chat.tsx` 的 pending、草稿、sessionStorage 或标题。使用 `accountFetch` 和登录一致性校验，私密引用只在当前受权上下文解析。无来源时用文字说明如何在这里提供有权材料，不跳出对话。

## 模型能组合什么

建议只定义一套很小的展示语法。数据接口只回本次显示获准的行、列、单位、时点、证据定位、质量、格式、可选参数和状态。模型输入可以只含这些元信息。目录从宿主支持的版本与当前结果能力取交集。初始只给用途摘要，决定画图后再给对应字段和组件约束。

```json
{
  "version": 1,
  "resultId": "r7",
  "rev": 2,
  "root": "body",
  "nodes": [
    {"id": "body", "kind": "stack", "children": ["summary","allocation","move","end","source"]},
    {"id": "summary", "kind": "summary", "bind": "impact"},
    {"id": "allocation", "kind": "compare", "dataset": "weights",
     "label": "market", "columns": ["baseWeight","scenarioWeight"]},
    {"id": "move", "kind": "number", "param": "hkPriceShock", "onInput": "preview", "onCommit": "apply"},
    {"id": "end", "kind": "action", "action": "end"},
    {"id": "source", "kind": "evidence", "bind": "basis"}
  ]
}
```

这是宿主校验后计划的例子。`r7` 为短别名，`resultId / rev` 必须与 `Projection.link` 一致，由服务端绑定。`bind=impact` 指宿主的 `summaryMarkdown`，`bind=basis` 指 `evidence` 中的定位，`param` 指 `controls[].id`，不能由模型填值。隐藏只允许显示百分比两位时，`datasets.weights` 的一行如下，列声明给出 `format=percent2`。相对变化仅传 `"0.0474"` 或已格式化的摘要，禁止再发高精度比率。服务端按原始精度计算后才量化，不能从投影反向重算。

```json
{"id":"row1","cells":{"market":"港股","baseWeight":"0.4737","scenarioWeight":"0.4975"}}
```

**v1 计划校验。** 顶层只接受 `version, resultId, rev, root, nodes`。模型只提 `root, nodes`，宿主填绑定与版本。每个节点有唯一 `id, kind`，其余字段按种类封闭。`stack / row / disclosure` 仅接子 ID，`summary / evidence` 接授权 bind，`table / compare / keyValue` 接 dataset、label 与 columns，`chart` 只接 dataset、mark、x、y、可选 group、上界 y2 和实际/预测分界的字段 ID。`number / range / select / dateWindow` 只接声明过的 param 和允许的 onInput / onCommit，`action` 只引用宿主允许的当前操作。日期窗或选项如影响指标口径也须走同版 preview / apply。毫无绑定的图、重复节点、孤儿、相同子节点被引用两次、隐藏列被图例引用、无数据却有指令都降级。计划校验后再以本地静态注册表创建组件。客户端不能把计划回送为命令。

- **组件。** 布局只需纵向组合、紧凑行、展开。内容含摘要、键值、语义表、比较、图、证据。参数含数字输入、区间、单选与日期窗。动作由业务结果授予，固定本地文案、图标和可用状态。刷新、保存、隐私和导出在受信操作区。结束、提交、错误、基准时间与来源有固定保底位置。计划指定同一动作时只用一次。无计划、组件返回空、图形库失败或输入不合法时仍可看已确认表、丢弃预览、结束情景和隐藏金额。
- **图形。** 可提 `mark ∈ {line, bar, dot, band, rule}`、维度、度量、分组、实际与假设分界及对照序列。轴类型、数量级、差额、汇总、分箱、缺失策略与上下界来自计算或已审查转换。不同币种、单位、会计口径混轴拒绝。排序和筛选可以局部进行，改变分母或生成新指标必须复算。每个点能定位到授权的事实或情景输入。
- **校验。** 严格 schema、拒绝重复键和未知属性，限制整数、精度、长度和单位。树只许唯一根、唯一子属、无环且所有引用已存在。绑定解析列 ID，禁止任意 JSON Pointer、原型链、表达式、自由 CSS、颜色、HTML、Markdown 数据标签、SVG 路径、JS、外部资源、链接动作和动态 import。数据中的文字一律转义。计划格式错误或超预算直接降级，允许模型在预算内修正可恢复的选择错误。未知版本显示同源静态结果，不猜测语义。
- **边界。** 交互名只映射本地固定处理函数，如展开证据、日期窗、复算、结束模拟。每次服务器重新核对能力，不因按钮出现就有权限。连接器、网页、PDF 和用户贴的片段只能作数据。以当前用户身份代取任意链接、执行 SQL、安装包、启动 Python 或向第三方传参均不在图表能力内。

## 谁负责复算与恢复

| 状态变化 | 操作 | 应当看到什么 |
| --- | --- | --- |
| 数据还没到 | 无假数字、空柱或默认曲线。已有基准可留在原位置并标「正在更新」 | 明确在取哪类数据，取消可用。失败指出是权限、过时、缺数据还是绘图错误 |
| 用户拖动、改数字、点时间窗 | 本地即时更新输入和选择。允许在已授权有限网格中查同一计算版本的预生成结果。其余在本机后端调纯函数预览，合并高频请求 | 不再调用 LLM、数据商或写持仓。预览未返回时保留上次确认值并标待算。只接受当前修订和最新 requestSeq |
| 用户松手或提交 | 松手仍为预览，明确点「应用」或输入框 Enter 才 `apply`，Escape 丢弃预览。预览与正式应用分开。提交时按基准版本和期望修订作条件更新。服务端按原始精度复算 | 一次替换标题、比例、表、图、说明和可复制内容。用户继续追问时使用已提交值。网络失败不能把旧结果标成新结果。未决命令按原键查状态，预览期间禁止导出或把未提交值说成正式结果。 |
| 用户结束或纠正 | 结束只撤销情景覆盖并递增修订，作废在途预览。纠正只替换有指示的参数 | 显示原时间的原基准，保留隐藏设置。历史模拟标「已结束」。重复结束无副作用 |
| 用户刷新实际行情 | 独立发起有权限、有时间戳的取数。活动情景下只提出保留旧情景、结束后刷新或在新基准重算的选择，明确指示时照做 | 严禁静默滚动基准。刷新失败旧值原时点不动。新旧数据不可拼成一张假实时快照 |
| 过期、断线、换标签、重新登录、撤权 | 按结果与当前受众重读，校验基准、版本和授权代次。客户端状态不能恢复权限 | 临时材料到期明确提示需重新取数。旧快照不会伪装成今天。已撤销结果清空缓存和可见内容，不展示旧图 |

**轮次结束后的同步。** 按[结果与交互接口](../finance/architecture.md#结果与交互接口)，命令成功后读回当前版并失效旧位置。`BroadcastChannel` 只发同浏览器失效信号。跨设备依靠可见结果按会话批量调用 `results/check`。建议敏感结果最长可见 15 秒，活跃时在期限前续验，使用单调计时扣除请求耗时，实际期限取服务端 `validUntil` 和来源到期中更早者。服务端即时拒绝撤权后的新读写，设备收到失效或复核失败即清屏。离线、页面冻结不能承诺瞬时远程擦除。

- 详情、原文、预览、导出与命令响应均核当前登录、会话、消息修订、resultId、rev、privacyEpoch、rightsEpoch 及本地请求序号。较早返回不能覆盖较新决定。账号、隐私、可见性或授权变化时取消在途请求，撤销临时下载对象，清空图表、可读副本和内存。
- `main.tsx` 工作区隐藏时 Chat 仍可能挂载。`pagehide`、切到活动或后台、退出、断网和超时立即卸载受保护结果，隐藏页面零轮询。恢复焦点、重新联网、`pageshow` 或浏览器前进后退缓存恢复先重验，再显示。普通消息仍遵循现有阅读位置和草稿行为。

**持久化。** 焦点、悬停、未提交输入、图层布局只在当前页面。会话级模拟保存有期限的基准引用、参数和修订，不存历史持仓副本。有效期不得超过数据许可或授权。正式保存后才进入研究版本，保留事实引用、假设、公式和渲染版本、显示口径、来源时点和可留存的最小结果。重放可替换布局，必须能解释数值差异。重算用旧输入与原版本，重新研究创建新版本。许可不允许重放时不承诺可重现。

**建议性能预算，待测。** 普通回答不加载图形依赖，不因图形增加网络请求。单回复默认一个主视图，计划上限 32 KiB、40 节点、深度 6、6 条序列、2,000 可视点、详情压缩前 256 KiB。超限先用明确标注的保极值聚合或分页表，不能默默抽掉异常。图形代码独立懒加载，测冷加载包差量。目标设备本地控件反馈 p95 ≤ 100ms，热态本机复算至绘制 p95 ≤ 300ms，拖动期间最多一个在途预览和一个最新待发值。首屏一次挂载，观测容器尺寸，切出时取消过期请求、解绑监听。验收记录设备、浏览器、数据量和冷暖条件，未测试不能声称达标。

## 哪些信息永远不能离开边界

先把**可看到什么**和**可传给谁**分开。本人能看完整金额不意味着允许给云模型、报价商、搜索、分享接收人或后台 Worker。隐藏从服务端按列白名单重建投影开始，不能仅用 CSS、蒙层、格式化成星号、前端删字段或保存整页截图。隐藏状态在模拟、结束、刷新、复制和重连中沿用。若显示状态切到隐藏，先卸载现有可逆数据并停掉旧请求，再确认服务器策略，失败时留在安全占位。服务器对旧引用只给更严格的投影。解除隐藏必须来自本人明确操作，且不能恢复已撤回的数据。

- 先按来源条款、当前人、目的、渠道和金额策略求交集，再构造 Markdown、图数据、工具回执摘要、无障碍树、打印件和分享物。结果的字段标签也可能泄密。检查 tooltip、轴、SVG title/desc、aria、键盘明细、下载文件、PDF 文本层、表格隐藏列、公式、缓存、文件名、URL、埋点、异常、服务端日志和预生成缩略图。前端不把完整结果写入本地存储、广播或第三方遥测。
- 隐藏模式禁止总额、分项金额、盈亏金额、数量、成本、净值、份额与单价的可逆组合。仅允许批准的舍入比例、相对变化和足够宽的分组。限制用户已知绝对增量、多轮差分和任意窄筛选造成的反推，例如在隐藏总额下请求「增加固定金额后给我精确权重」应改用相对参数或拒绝。类别、集中度甚至组合代码本身仍属私人信息。小样本或已知一项可反推总额时进一步归并、粗化或不分享。隐藏不能保证外部持有额外资料的人无法推断。无法安全投影就不给导出。
- 分享时新建独立受众投影，再生成文件或只读副本。不带原结果句柄、授权令牌、内部来源路径、能还原私有数据的参数或隐藏工作表。复制和分享用允许的字段重新排版，拒绝用聊天全文、DOM 或原始 JSON 作为默认输入。外发另走现有明确授权和真实回执。不能远程收回已被人保存的文件，发出前讲清受众和剩余信息。
- 运行器不发起第三方网络。离线也能绘制。详情仅由宿主同源受权获取，敏感响应 `private, no-store`。禁用外部字体、远端图标、任意数据 URL、消息驱动的脚本和跨源事件桥。过期、退出和权限变化清理可读副本。用户自己写入的历史明文与已交付内容另按原会话撤回能力处理，不能声称隐藏动作能抹掉既往披露。

完整通过条件见[四轮数值与泄漏验收](../finance/acceptance.md#四轮组合验收)和[实机对照](../finance/acceptance.md#实机-computer-use)。评审时必须能拿出一张有用的图、一张应当删掉的图和一条纯文本就足够的答复，解释选择依据。
