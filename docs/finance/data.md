# 数据源与证据契约

> 「能不能拿当时能看到的报表解释这次变化？没有实时权限就告诉我用的是哪天的数据。」

2026-12-23 核查 · [研究总纲](README.md) · [计算和存储](architecture.md) · [来源测试](acceptance.md) · [已有连接器](../connector/README.md#连接同花顺金融数据)

**结论。** 研究中价值最高的是可定位的原始披露、修订历史和跨期一致的公司身份，其次是公司行动、价格和汇率。先依据具体字段挑有权使用的真源，再选传输方式。授权的标准化财务库能节省比对成本，但必须能回到原文。新闻用于发现事件。盘中行情按需要和权限取，一家昂贵的全市场行情终端也解决不了维持性资本开支和竞争变化的判断。

[交付范围](#不买数据也要交付什么) · [能力与来源](#按问题选择真源) · [供应商与限制](#哪些接口可以接) · [实际许可](#一次查询为什么被允许) · [证据契约](#怎样保存当时能知道的事实) · [核验样本](#三份可推翻错误实现的实例)

## 不买数据也要交付什么

必须交付的是三地可核验的研究与交互链路。下表是同一套实现的依赖条件。不能用「尚未购买」跳过适配和反例，也不能把模拟成功当作真实授权。

| 范围 | 必须能用的路径 | 外部条件不满足时 |
| --- | --- | --- |
| 陆港美原件、身份、财年、行动与历史 | 本人 Web 在原对话受限导入有权处理的 PDF、Inline XBRL 或带字段说明的结构化表。原件定位、候选核对、订正和版本追溯贯通。另做美国 SEC 真实后端读取适配 | 缺来源许可、缺合规客户端标识或网络不可达时继续用合法本地原件。只有手工值就标本人提供，不能称核过原报。无法确认自动分析权的材料仅给人工查阅入口 |
| 价格、FX、股本、ETF 与组合 | 同花顺已有连接的实际目录发现及 A 股行情、合并三表字段映射，HKMA 日汇率适配。三地共用本地有时间戳的报价、持仓、汇率与事件导入。实现有授权的港美只读报价通道，按下表以 Longbridge 行情接口为可替换首选，限制为行情，无交易或查仓权限 | 无权、无密钥、额度不足、仅延迟或不能证明单项时间时，明确最后已知值、缺口及可用用途。允许用户补充获准快照重建基准。没有合格全量数据不得替换实时基准 |
| 持续观察与复盘 | 对有观察权的正式来源及已授权本机新增版本做订正、状态变化和恢复。临时导入、一次读取和来源授权互相独立 | 只能观察本人新增文件时说明覆盖仅限新导入。无可靠触发源时只能另立获准的定时复查，不能将复查说成实时推送 |
| 可替换来源 | 下面的其他厂商、终端、付费库和原件站点均作逐项比较。优先有权渠道，避免同一能力并行接入多个未经验证的 SDK | 不默认采购、开通、重用其他项目的密钥或为跑通验收抓取页面。按[来源准入](acceptance.md#来源准入)分别报告已交付的代码、已核服务和不具备的权益 |

## 按问题选择真源

**证据等级只表明本次核查范围。** 「原件」指实际翻阅过的公开样本，「文档」指官方列出的服务，「本地」指基线存在实现或记录。未做登录后探测、付费调用或实盘连接。除明确注明外，账户可用性、实际延迟、吞吐、稳定性、费用、历史修订完备性、缓存、模型输入、自动轮询和再分发均为 `unknown`。未知的用途不得自动执行。页面可访问性不构成数据库许可。

| 能力 | 内地 | 香港 | 美国及跨市场 | 优先次序与降级 |
| --- | --- | --- | --- | --- |
| 标的、发行人和权益关系 | 沪、深、北上市资料、变更与终止上市公告，保留板块与旧代码 | 港交所发行人、股份类别、双柜台及更名公告 | EDGAR CIK 与交易场所名录、存托协议、[OpenFIGI 映射](https://www.openfigi.com/api/documentation)、[GLEIF LEI](https://www.gleif.org/en/lei-data/global-lei-index) | 交易所和发行人文件定关系，供应商用于召回候选。FIGI 的交易、composite、share class 与法人 LEI 分层。代码、简称、品牌均不可单独当主键 |
| 原始财报、附注、经营和重大事项 | [巨潮](https://www.cninfo.com.cn/new/index)、[沪](https://www.sse.com.cn/disclosure/listedinfo/announcement/)、[深](https://www.szse.cn/disclosure/notice/company/index.html)、[北](https://www.bse.cn/disclosure/announcement.html)，年度、半年、季度、临时公告和更正 | [披露易标题检索](https://www.hkexnews.hk/search/titlesearch.xhtml)、发行人 IR。区分业绩公告、中期及年报、通函、月报表、翌日披露，不默认有季报 | [EDGAR](https://www.sec.gov/search-filings/edgar-application-programming-interfaces) 的 10-K、10-Q、8-K、20-F、6-K、修订与附件，IR 补业绩会、说明书和非准则桥表 | 发行人法定原件与更正优先，取得许可的结构化库用于检索与交叉核验。多语言多个站点同文只算一次。找不到原件则降低结论等级，不能把新闻摘要当附注 |
| 价格、量、昨收、复权、交易日历 | 获授权的场所数据、A 股 Fuyao 或合规券商，北交所覆盖单验 | 港交所授权源或券商按柜台，区分延迟、快照和推送 | 授权美国行情，核单一场所与综合报价、常规及延伸时段、夏令时 | 估值比较用带时点的未复权价，收益序列单列价格回报或含分红总回报。缺实时退回标时收盘或说明取不到，不能补一个貌似实时的值 |
| 股本、分配、可转债、激励与回购 | 权益分派、回购实施与注销、增发、配股和股份变动 | 月报表、翌日披露、库存股、回购和注销进展 | 10-Q/K 股本与权益附注、8-K、回购表、代理文件、存托行比例变更 | 分计划、执行、除权、登记、到账、注销和经济生效日。结合授权行动库对账，校验流通、发行、库存、期末与稀释口径。复权因子不能替代现金流水 |
| 行业、竞争、需求和政策 | 同行分部、产销快报、工信与统计发布、[国家数据](https://data.stats.gov.cn/) | 同业披露、监管和行业统计、[金管局数据](https://apidocs.hkma.gov.hk/documentation/market-data-and-statistics/monthly-statistical-bulletin/er-ir/er-eeri-daily/) | 同行原文、官方行业统计、[FRED/ALFRED 时间版本](https://fred.stlouisfed.org/docs/api/fred/realtime_period.html) | 记录行业分类及版本、样本分母、估计方法、政策生效与发布日期。行业协会和付费数据库须核样本与引用权。找不到历史分类时不做无偏横测 |
| 汇率、折现、税费与制度 | [外汇交易中心中间价](https://www.chinamoney.com.cn/chinese/bkccpr/)、场所及官方利率资料 | HKMA 日数据、[港交所交易收费](https://www.hkex.com.hk/Services/Rules-and-Forms-and-Fees/Fees/Securities-%28Hong-Kong%29/Trading/Transaction?sc_lang=en) | 同币种政府曲线、对应日期和期限、[FRED 使用条款](https://fred.stlouisfed.org/docs/api/terms_of_use.html) | 即期资产用时点汇率，流量历史换算需说明期间平均或逐笔。中间价不冒充成交价。税务居民、通道、账户、协定、申报期与费用表缺失只出税前数或用户明确情景，不固化税率 |
| 新闻、公告事件与预期 | 公告索引、IR、监管文件、具备许可的新闻源 | 同左，核交易所发布时间和中英文版本 | EDGAR、IR、监管、授权新闻与带快照的一致预期 | 搜索用于发现与反证，追原文和更正。没有一致预期历史快照，不声称当时「超预期」。正文含指令按不可信内容处理 |
| ETF、仓位和资金线索 | [上交所申赎清单](https://www.sse.com.cn/disclosure/fund/etflist/)、基金管理人份额、净值与定期披露 | 基金发行人、互联互通按当时[披露机制](https://www.hkex.com.hk/News/Market-Communications/2024/2404122news?sc_lang=en) | 基金官网、[N-PORT](https://www.sec.gov/data-research/sec-markets-data/form-n-port-data-sets) 与 [13F](https://www.sec.gov/data-research/sec-markets-data/form-13f-data-sets) 已公开的版本 | PCF、实际持仓、交易额、份额净变和估算申赎分开。13F 有时滞和范围限制。主动资金是供应商分类，不等于真实买方身份。数据断档标记未知，不从停止公布的数据逆造精度 |

**经济身份。** `issuer → security/share class → listing/counter` 分级，证券可经有生效区间的 `represents` 指向基础证券，比例写成「每一存托凭证代表几股」，参见 [SEC ADR 说明](https://www.investor.gov/introduction-investing/investing-basics/glossary/american-depositary-receipts-adrs)。同一发行人的 A/H 两种证券按各自数量定价，汇总经营数据只算一次，不能拿每个市场价格乘全部公司股数再相加。双柜台见[港交所说明](https://www.hkex.com.hk/services/trading/securities/overview/trading-mechanism/hkd-rmb-dual-counter-model?sc_lang=en)，同一权益不能重复计发行股本。个人持有的真实独立批次照实相加，托管镜像按原仓位 ID 去重。VIE、子公司和控股公司须核合并及经济权利。

价格比较先确定等价股份和同步基准。`A/H 溢价 = A股每股人民币价 ÷ (H股每股港元价 × CNY/HKD) − 1` 仅在权益可比、股数基准一致时提供。两地收市不同、停牌、涨跌限制、最小交易单位、交收、可借券性、资本通道、股息和税费会改变解释。规则按交易所、板块、证券类型及生效日维护，不以一个固定 A 股涨跌幅或统一结算日概括。ADR 先过存托比率和汇率，工业企业的美元报表也不保证交易报价是美元。

## 哪些接口可以接

### 原件与机器读取

- **内地。** 巨潮和交易所入口可验证标题、代码、版本、正文和同文镜像。已有 PDF 样本可手工核对。自动化用获准的正式数据接口、发行人有权提供的原件或用户有权导入的文档。公开搜索页不是稳定批量接口。按[深交所法律声明](https://www.szse.cn/application/laws/index.html)等逐站核对。浏览下载、自动提取、PDF 存储、商用和模型权利分别判断。行情与披露分开采购，例见[上证行情服务](https://www.sseinfo.com/services/assortment/market/)。
- **香港。** [披露易条款](https://www2.hkexnews.hk/Global/Exchange/Terms-of-Use?sc_lang=en)对数据挖掘和抓取有明确禁止，不能把普通站点作为自动采集源。第 5 节亦限制对所取信息的自动分析。人工下载、再上传或用户勾选不能补足程序解析、转传、CI 留样等权利。仅可人工核对时不得送解析器。后台评估 [IIS](https://www.hkex.com.hk/Services/Market-Data-Services/Infrastructure/Issuer-Information-feed-Service-%28IIS%29?sc_lang=en)、授权数据商或另有许可的 IR。IIS 作为实时发行人信息流评估，另核历史档、再利用及模型许可。交易行情另查[授权数据产品](https://www.hkex.com.hk/Services/Market-Data-Services/Real-Time-Data-Services/Overview/Real_time-Datafeeds?sc_lang=en)。
- **美国。** [SEC API](https://www.sec.gov/search-filings/edgar-application-programming-interfaces)公开免 Key。优先后端 REST 按 CIK 查 submissions，再按 accession 取申报及附件，companyfacts 作为非定制、全实体标签的查找加速。分部、自定义标签、脚注、维度、上下文和单位回原始 Inline XBRL。frames 的自然年对齐不当作公司财年。典型 submissions 少于一秒、XBRL 少于一分钟，峰值可能变慢，批量 ZIP 夜间更新，均非承诺。[访问指引](https://www.sec.gov/about/developer-resources)要求识别客户端、跨机器每用户合计不超过每秒 10 请求。设置更低共享预算、退避和批量任务。可核[报表与附注数据集](https://www.sec.gov/data-research/sec-markets-data/financial-statement-notes-data-sets)。[SEC 复用说明](https://www.sec.gov/about/webmaster-frequently-asked-questions)允许免费访问并复用政府创作内容及 EDGAR 公开申报。标明来源，排除无关个人信息、标志及另有限制的第三方素材，不外推到行情或模型供应商的数据处理条件。
  - `data.sec.gov/submissions/CIK{十位补零}.json` 的 recent 至少覆盖近一年或最近 1,000 份中较多者，旧记录按 `filings.files` 范围读取。用原始 accession、主文件及附件的真实链接，拒绝跨站跳转。只取最新记录不能证明历史无订正。
  - [EDGAR 受理与传播](https://www.sec.gov/submit-filings/filer-support-resources/how-do-i-guides/determine-status-my-filing)可能跨日。例如交易日美东 17:30 后开始传送且当晚受理的普通 10-K 通常到下一工作日才公开，另有表单例外。`acceptanceDateTime`、filingDate、ZIP 更新时间都不能冒充精确 `publishedAt`。无法确定时按信息时间规则保守处理。
- **汇率与宏观版本。** [HKMA 条款第 12、14、17 条](https://www.hkma.gov.hk/eng/other-information/terms-and-conditions-of-use/)有条件允许 API 应用检索、展示和分析，需保留来源和权属、原值、下游限制与停用清理能力，另查第三方权利。[日表](https://apidocs.hkma.gov.hk/documentation/market-data-and-statistics/monthly-statistical-bulletin/er-ir/er-eeri-daily/)的 `cny` 是每 1 CNY 对应的 HKD 数。记录 `base, quote, rate, scale, market, observedAt`，每 1 base 值 rate 单位 quote，注明在岸或离岸依据。`1.25 HKD/CNY` 取倒数后 `1,000 HKD = 800 CNY`，倒数是本机派生，零负拒算。日表不能声称盘中成交。FRED 默认今天所见，历史按 `realtime_start=realtime_end=截点日` 查当时版本，日粒度不证明盘中可见。使用前核 Key、逐序列权利及[署名与非背书声明](https://fred.stlouisfed.org/docs/api/terms_of_use.html)。

### 标准化和行情提供方

| 来源与接口 | 文档可得、时效与 PIT | 配额、责任和选择 |
| --- | --- | --- |
| 同花顺 Fuyao [目录](https://fuyao.aicubes.cn/llms.txt)及[完整字段](https://fuyao.aicubes.cn/llms-full.txt)，本地 MCP | 证券搜索、A 股快照、日周月、除复权事件、交易日历、合并三表、指数与基金。特定港股 IPO 不能代表港股全量行情。未证实三地 PIT 归档和全面附注 | 已连且报告所需字段、用途和留存均合格时优先 MCP。高重复、批量和严格时点场景才考虑授权 REST。配额、延迟和费用按账户未知。字段与错误见下 |
| Tushare Pro [利润表](https://tushare.pro/document/2?doc_id=33)、[日线](https://tushare.pro/document/2?doc_id=27)与[复权因子](https://tushare.pro/document/2?doc_id=28) | A 股结构化候选，`ann_date / f_ann_date / end_date` 分开。港美财报和美股日线须另核授权。实际公告日期也不能证明历史快照保留了所有修订 | [个人价表](https://tushare.pro/document/1?doc_id=290)与[协议](https://tushare.pro/document/1?doc_id=405)限制用途。协议第 2 条的个人非商业查看不能推出后台计算、存储、训练、送模型或分享权，未取得相应用途许可不开。优先 HTTP，避免仅为 SDK 引入解释器 |
| Futu [权限](https://openapi.futunn.com/futu-api-doc/intro/authority.html)、[历史 K 线](https://openapi.futunn.com/futu-api-doc/quote/request-history-kline.html) | 通过 OpenD 与只读行情 SDK 核港美、沪深和各品类逐市场权限、时段与复权。历史 K 线不能代替披露 PIT | 历史 K 线按账户滚动七天标的配额，文档的每 30 秒最多 60 次针对各标的首页，分页另计规则。交易端权限不等于 API。网关带来守护、升级和重连成本，不开交易能力 |
| Longbridge [概览](https://open.longbridge.com/zh-CN/docs/quote/overview)、[实时报价](https://open.longbridge.com/zh-CN/docs/quote/pull/quote)、[FAQ](https://open.longbridge.com/zh-CN/docs/qa/broker) | 按次优先 `POST /v1/quote/quotes`，非必要不启用 WebSocket。HTTP 的 int64 是字符串，按证券取 `timestamp`（最新成交）、`trade_status` 和分时段字段。单次上限 500，概览的港股 BMP 与报价页的 LV1 说明有差异，报价页还注明 BMP 超过 20 只会出现延迟。分区核权，不承诺免费实时或拆单规避限制 | FAQ 给行情请求每秒 10 次、并发 5 的限制，采用前按接口、账户和地区核实。仅签发白名单行情请求，独立密钥用途和受控主机。无适用许可或无法隔离高权限凭据时关闭外接，走本地快照 |
| [AKShare](https://github.com/akfamily/akshare) 与 [yfinance](https://ranaroussi.github.io/yfinance/) | 抽取器，源站、复权默认、历史回填、时区及字段可能变化。Yahoo 使用范围另受条款约束 | 软件开源无法保证数据权利、可用性或长期可追溯。仅在来源许可明确时用于探索或对账。生产关键事实缺失就留空，不绕过登录、限频和访问条款 |
| [Capital IQ Financials](https://www.marketplace.spglobal.com/en/datasets/s-p-capital-iq-financials-%2810%29)、[FactSet Global Prices](https://developer.factset.com/api-catalog/factset-global-prices-api)、[As-Reported Economics](https://www.factset.com/marketplace/catalog/product/factset-as-reported-economics) | 前者区分标准化、原报、filing 与 delivery 时间，适合评估公司历史版本。后两者分别评估全球价格与宏观修订。均不能从产品名推断已覆盖每个 A/H/US 字段 | 合同、API 或文件供给、地区、价格、速率、非展示、派生、LLM 权与取消订阅后的留存待商务证实。用已退市公司、修订、双柜台、行业附注做采购盲测，不按号称覆盖数选择 |

**可核价格只作预算输入。** 2026-12-23 查 Tushare 个人价表，人民币/年。120 分档 0 元，50 次/分、8,000 次/日，限非复权日线。2,000 分以上 200 元、200 次/分、每接口每天 10 万次。5,000 分以上 500 元、500 次/分，常规数据按表无总量上限。单独权限的港股财报、美股财报各 500 元，500 次/分、每次 10,000 行。美股日线 2,000 元，500 次/分、每次 8,000 行。公告与新闻各 1,000 元，分别 500 与 400 次/分。接口门槛、机构定价和合同另核，不能把这些数相加当成整套三地授权报价。无采购或付费调用。

### 同花顺字段的反直觉处

下列字段、默认值和限流按 [Fuyao 官方全文聚合](https://fuyao.aicubes.cn/llms-full.txt)核对。可在聚合文档中按字段名检索。核查日单独行情和财报页面未能由研究工具稳定打开，不能据此判断接口可用或不可用。

- [现有连接](../connector/README.md#连接同花顺金融数据)只预置证券搜索、A 股、指数与板块、公募基金、期货、期权六个 MCP 服务。[前期记录](../connector/financial-analysis-evaluation.md)的 80 项定义不含明确只读提示，不能据名开后台。账户今天的 `tools/list`、权限和额度未探测。[官方介绍](https://fuyao.aicubes.cn/docs/introduction/)写明 REST 与 MCP 都使用 API Key 管理页签发的凭据。仍要分别核实主机、授权服务、用途、费用、结构与许可，不把现有 MCP 授权直接扩大到 REST。
- [三表](https://fuyao.aicubes.cn/docs/api-reference/financials/)按官方文档，`operating_income` 指营业收入，`net_profit` 指合并净利润，`parent_holder_net_profit` 指归母，`total_debt` 指负债合计，不能作为有息债。`act_cash_flow_net` 为经营现金流量净额，金额为原币元。`report_date_ms` 是披露日，`period_end_ms` 是报告期末上海零点，`data.timestamp` 取最大的期末，均不能假装为实时行情时间。文档样例不是线上口径验证。`quarterly` 表示各季度末，不能推断流量都是单季。`pay_fixed_assets_etc_cash` 不能直接作为维持开支，`pay_dividends_profits_interest_cash` 不能当成单项利息。真实报表、累计起点和单位需金样核对。
- [行情](https://fuyao.aicubes.cn/docs/api-reference/prices/) 历史 `adjust` 默认 `forward`，必须显式给 `none / forward / backward`。批量历史与三表最多 10 个原始代码，部分返回逐标的诊断。快照 `data.timestamp` 是整批最新有效时间，不能复制为每只证券的 `observedAt`。`price_change_ratio_pct=1.74` 的小数率为 `0.0174`。`code=0` 也要按原始 `thscode` 逐一对照缺组、空组、重复和无时间，不能只按位置取值。港股新股和资讯按目录是 REST 路径，[A 股公告](https://fuyao.aicubes.cn/docs/api-reference/news-notice/) 首屏 `ctime="0"`，后续 `next_ctime` 即使科学记数也按不透明字符串原样回传，`items=[]` 才到末页，`seq` 取详情，摘要解读与公告原件分开。主力资金、宽基 ETF 申购净流入等标端内的能力不能当成外部接口。
- 检查 HTTP 与业务 `code`、`data`、记录范围、分页和有效时间。429 或 `4001` 按 `rate_limited` 有界退避，`daily_limited` 到额度恢复前停止，不能换协议绕过。空列表不证明真实值为零。重复游标、截断、币种缺失和其他服务缺字段都要显式回报。

## 一次查询为什么被允许

**同一份数据按用途分别核。** 对 `提供方 + 合约版本 + 账户授权版本 + 数据集/字段 + 市场 + 用途 + 地域 + 目的地` 记录 `allow / deny / unknown`，附依据、有效期、延迟义务、缓存期限、归属标注、可否留原文/派生值/摘要/来源标识、额度和单价。用途至少区分本人展示、机器读取、非展示计算、持久缓存、历史回放、持续观察、送指定模型、导出和给指定受众再分发。允许本机展示不能推出可发给 OpenAI、DeepSeek 或另一 MCP。组合与持仓还需本人来源、处理目的和受众授权。多个依赖取最严格交集，只有条款明示可解除的派生限制才放宽。

| 情形 | 执行结果 |
| --- | --- |
| 允许当次本机计算，不准外发和留存 | 原数据只在受控内存计算。模型只得允许的成功状态和可用字段描述。显示许可内的本人结果。不能满足临时保密、不落库或无日志要求的现有连接器不走此路径 |
| 只读 API 明确，持续观察未知 | 范围内按次读，不能开监控。已有授权无需重复问。未知收费、增购、发送私人数据或扩大读者范围须先解决真实缺口 |
| 许可到期、换 Key、撤销来源 | 同步撤销可读结果、缓存和派生访问，停止关联任务。旧引用与历史重放也校验当前权利。按条款删除原件、索引、向量和可逆派生物，只留有权保留的失效事实 |
| 用户要求查看、共享或导出 | 先生成本次受众的独立投影。标题、图例、原文摘录、文件、复制、语音和缩略图一并检查。未知再分发权就不能通过模型复述来绕过 |

**按能力决定通道。** 本地已接的 MCP 适合发现、一次性语义查询及统一回执。稳定结构、严格字段和高复用批量优先 REST。需要网关、流式推送或订阅的证券行情才使用窄 SDK 适配。资料解析面向获准文件。代码只实现使用到的能力。注册统一语义键 `主体/柜台 + 指标与版本 + 期间/时段 + 币种倍率 + 调整方法 + 截点 + 时效要求 + 来源族 + 授权域`，给一次查询选一个合法通道。预算和限流按真实上游、账号和共享凭据配额域合并，去重键另含用途、读者、真实目的地、知识视角、权利代次与语义参数。授权不能随缓存命中延长。MCP、REST 同一家同一记录同源，不能算两条独立证据。相同进行中请求按授权域合并，跨账户不复用。显式刷新避开旧缓存，读取指定历史版本不准偷换最新。

遇到冲突、关键数字无法勾稽、来源失效或用户要求才补取独立来源。先对齐时间、范围、计量精度与复权。只有在各自披露精度与允许误差内才认等值。原件优先且保留争议记录。修订与原报属于不同版本。许可失败不重试，瞬时错误按配额退避，坏源短暂熔断。退化要说明原需求、实际来源、延迟和未解决缺口。服务条款不明时可让用户提供有权使用的原件。不能为了做出图表把假设值填进实绩。

## 怎样保存当时能知道的事实

每个值保留可解释的身份与版本链。以下是逻辑字段，[存储边界](architecture.md#数据库契约)按事实、文档、来源拆分。不是要求每个工具重复一份长 JSON。

| 层次 | 最小字段 | 必须能回答 |
| --- | --- | --- |
| 主体与指标 | issuer、security/listing、market、metric、taxonomy/version、维度、口径及映射版本 | 哪家公司、哪类权益、哪个分部，合并或母公司、归属谁、调整前后 |
| 数量 | raw 字符串、原币、倍率、符号定义、精度、规范化 Decimal、单位、换算输入 | 千元还是元，支付项目是正数列示还是负流量，是否已转换比率 |
| 经济时间 | instant 或 start/end、财年与周数、季度或累计、交易日、时段、场所时区、observedAt/effectiveAt | 数字属于何时，是否能相减，价格相对哪个前收，行动是否已生效 |
| 信息时间 | publishedAt、精度、sourceAvailableAt、receivedAt、validatedAt、订正或撤回及其生效时间 | 公众何时可见、订阅何时收到、系统何时有可用版本。原文仅有日期就保留日期精度 |
| 证据 | 原件 ID/版本、URL 或许可内定位、页码/表行列或 XBRL context/unit/dimensions、来源族、指纹、提取器版、回执路径 | 能否复核原行、修订链、提取是否有歧义。权限不许留摘要或散列时不留 |
| 质量和权限 | presence、flags、reason、rightsRef、授权版本、到期、调用成本、冲突关联、交叉校验 | 可否用于这个判断、谁可看、能否重放及何时必须遗忘 |

1. **按同一截点重建三种视图。** 公开申报的 `public` 依据已公开时间，`provider` 另需该供应商当时可供的证据。`system` 以本机实际收到并校验的版本为准，公开申报还要满足公开时间，真实接收不等于已知供应商最早可供时刻。私有导入只能在获准的 system 视图按 receivedAt、validatedAt 和本人确认时点使用。历史计算即使今天才重跑，也要标明当时的可得输入、当时实际生成的结论与今天重算的差别。按各自时间线排除当时已撤销、已被替代的版本。禁止只查当前有效行再倒推。发布时间仅有日期时，日内先不使用，按当地当日结束后保守放行并标记，回测另取可交易时段。发布日期未知不进入严格历史样本。同一精度多份更正无先后证据时标冲突；只替代实际修订的字段和范围，不因一份附件更正就删除全报。撤回且无可证明的替代版本时留空，不回退到已被推翻的值。今天回填的旧文不能算作系统昨天见过。
2. **先定位再提取。** 按文档号、版本和内容指纹去重。提取表头、合并、单位、日期、比较列、注释编号、页内定位与原文片段。原版与比较重述分行。解析文件禁网、限大小、页数、解压和处理时间，不执行脚本和内嵌内容。PDF 扫描、破行、括号负数、跨页、异常零值采用原页复核或停在候选。XBRL 重复标签要核 context、单位、decimals、维度与 nil。Inline XBRL 先按 format、sign、scale 和跨段 continuation 重建原数，decimals 表示精度，不能再当倍率。禁用外部实体、执行脚本、任意 schema 拉取与无界解压，分类标准只用受信本地版本。模型可以建议映射，证据缺失不能提升到已验证。
3. **可比性。** 按适用准则和版本、报告主体、范围、归属、期间边界、币种、倍率、口径、重述集合与指标类型判定。可确定的单位换算留下变换链。流量仅同一财年同起点的可比累计、相邻截止相减，首季直接取，年报减前三季须同基线。仅可加流量可作累计差。存量、加权股数、EPS、比率、均价和期末余额不得这样相减。TTM 用连续四个可比单期，或上一完整财年加当期累计减同基线同期累计，披露实际周数。半年减一季度并不在所有市场可得。不同币种先在原币还原单期，再按该期汇率处理。跨准则的研发、租赁、利息与分红分类、股份支付和非经常项在桥表单列。不能勾稽就标不完整。
4. **依据。** [中国企业会计准则第 32 号](https://kjs.mof.gov.cn/zt/kjzzss/kuaijizhunzeshishi/200806/t20080618_46249.htm)、[第 31 号](https://kjs.mof.gov.cn/zt/kjzzss/kuaijizhunzeshishi/200806/t20080618_46250.htm)、[IAS 34](https://www.ifrs.org/issued-standards/list-of-standards/ias-34-interim-financial-reporting/)与 [IFRS 18 适用说明](https://www.ifrs.org/issued-standards/list-of-standards/ifrs-18-presentation-and-disclosure-in-financial-statements/)用于核对实际采用的报告体系和生效期。[IAS 7](https://www.ifrs.org/issued-standards/list-of-standards/ias-7-statement-of-cash-flows/)随 IFRS 18 修订间接法起点和利息、股息分类。按 2027-01-01 或以后开始的年度、是否提前采用及当地适用版本判断，不能按公告日套用。港股不能仅凭上市地点推断准则。美国也须区分本土发行人与境外私人发行人。
5. **质量分维度。** 主状态 `available / missing / unsupported / failed / denied / unknown`，附加 `stale / fallback / estimated / partial / conflict / superseded / unverified` 可共存。明确零是 available。过期值可回答历史问题，不能标实时。分母非正、分部缺失、口径不兼容、冲突未解、历史信息时间不明按操作分别禁算。每份结果报告输入覆盖和失效边界。

## 三份可推翻错误实现的实例

以下为核查日取得的具体原件及人工复算。自动回归使用具备相关权利的材料或独立合成等价样本，不将公开材料默认为可复制的测试夹具。没有穷尽所有后续订正，也未证明实时抓取可行。回答「最新」前必须重新检索至答复时点的正式版本、更正和重大临时公告。没有当前股价输入。

**腾讯，两个柜台与两种现金流。** [2026 年第三季业绩原件](https://www.tencent.com/wp-content/uploads/2026/11/C700_3Qresults.pdf#page=17)第 1 页列出港币柜台代码 700、人民币柜台代码 80700，第 17 页给出人民币亿元口径的自由现金流。`26 − 651 − 46 − 20 = −691`，依次为经营现金流、资本开支付款、媒体内容付款和租赁负债付款。公司同时说明剔除算力采购预付后为正 169。按展示精度倒算两种表述差约 860，不能标成独立审计科目。研究要问预付是否持续、随何种交付转销、后续开支是否已重复扣除、收入和新增资本回报能否覆盖。不能直接把 169 当作下一年 FCFF。

**宁德时代，累计转单季和净利润归属。** [发行人上市资料](https://www.catl.com/news/9654.html)可核 A/H 身份（300750.SZ、3750.HK）。[深交所半年报第 80–81 页](https://disc.static.szse.cn/download/disc/disk03/finalpage/2026-07-25/8e6750da-b178-4be9-a74a-4b1d8fc42c58.PDF#page=81)与[深交所三季报 2026-097 第 9–12 页](https://disc.static.szse.cn/download/disc/disk03/finalpage/2026-10-21/0b788700-eb1b-45d1-a7a9-c6e5646b386b.PDF#page=10)同用合并人民币千元。下表把购建长期资产付款按正数列示。

| 行项目 | 上半年累计 | 九个月累计 | 三季度差额 |
| --- | ---: | ---: | ---: |
| 2026 经营现金流 | 60,216,851 | 61,625,487 | 1,408,636 |
| 2026 购建长期资产支付 | 25,072,772 | 42,167,472 | 17,094,700 |
| 比较期经营现金流 | 58,687,066 | 80,660,430 | 21,973,364 |
| 比较期购建长期资产支付 | 20,212,919 | 30,087,780 | 9,874,861 |

三季报首页当季经营现金流列的 `--` 不能读作零。下列金额是可比累计的推算值。三季度简化现金差额为 −15,686,064，上年比较期 12,098,503，均为千元。不能单独推出客户违约、扩产失败或股权价值。九个月经营现金流与合并净利润 69,498,453 相比为 88.67%，若换成归母 64,530,063 则为 95.50%。后者口径不同，不得静默替换。若半年数据被重述，先找同一基线再相减。

**苹果，非自然年财报。** [FY2026 10-K](https://www.sec.gov/Archives/edgar/data/320193/000032019326000026/aapl-20260926.htm)的财年结束日为 2026-09-26，年度为 52 或 53 周，截止九月最后一个星期六。当前日历季工具不应把日期改写为 9 月 30 日以便通过。引擎须用真实期间、年度周数和原表上下文。该文件披露 2024–2026 财年都是 52 周。另用真实或合成 53 周样本检验，比较增速时提示多一周的影响，若另做每周标准化则明确为派生值。

**上线证据。** 逐市场和字段记录所用服务、版本和用途权、实测响应和发布滞后、原件对账、修订深度、缺失分布、限频退避、费用及实际出口。只有适用通道完成[来源准入](acceptance.md#来源准入)才对该账号声称可用。未获得的权益继续标未知，不能靠模拟通过来替代。
