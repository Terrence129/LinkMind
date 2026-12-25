# 投资研究候选验收记录

2026-12-24（UTC+8） · [验收契约](acceptance.md) · [实机覆盖明细](coverage.md) · [隔离回放](../../scripts/investment/README.md)

**结论**　产品代码 `d6382e4517e4ca127d3fa1b90cd3356365542637` 可作为本机合成数据的内部验收候选。第四轮 Mac 验收共 33 个场景、87 条记录，21 条通过，36 条部分验证，30 条未运行，0 条已判失败。还有 66 条未完整验证，暂不能签收完整产品或据此开放正式服务。以下数字只涉及匿名样本。

## 公开 A 股对话复验

2026-12-24 在本机工作区使用真实 DeepSeek Flash High 和已连接的同花顺 MCP。普通聊天中只给出股票简称和分析请求，模型调用 [stock_market](../../backend/src/main/java/com/linkmind/connector/finance/StockMarket.java)，完成证券检索、行情、估值、利润表、经营现金流、资产负债表和未复权日线读取，并继续生成分析。自动搜索模式补充了网页资料。限定同花顺时另从 Chrome 发送问题，核对七项读取状态、回答中的来源、期间、估值、现金流及快照时点，桌面和窄屏均正常展示。在私人助手的原对话中复问，证券检索、行情、估值、利润表及现金流量表均有返回，最终正文包含两年对比。换标的验证了部分字段缺失。无匹配代码只查身份，最终回复说明缺口，无空白基准卡。

年度同比、利润率和现金流比率复用[报表计算](../../backend/src/main/java/com/linkmind/finance/calculation/StatementMetrics.java)。[字段测试](../../backend/src/test/java/com/linkmind/connector/finance/StockRowsTest.java)用合成值独立检查代码、时间、单位和报表字段。[数据库测试](../../backend/src/test/java/com/linkmind/conversation/ConversationMapperDatabaseTest.java)在临时库检查任一连接停用或版本变化使整次读取失效，并保持旧通用回执不可用。时间显示回放覆盖 320、390、760、761 和 1440 像素五种宽度。

本次复验仅覆盖上述路径，未核个股实时延迟、供应商费用、每条模型推论或跨市场覆盖，不改变下方合成数据验收的统计。

## 四次实机检查

| 产品版本 | 通过 | 失败 | 部分 | 未运行 | 本轮观察和后续处理 |
| --- | ---: | ---: | ---: | ---: | --- |
| `8a80b7b` | 3 | 2 | 32 | 50 | 初始模型只回显文本。回复操作图标对比不足、关闭弹窗后输入焦点丢失。随后加入本机工具调用回放，修复焦点和图标对比度（`7bc4f6a`、`568faeb`、`046c23c`）。 |
| `4640e20` | 9 | 1 | 21 | 56 | 上述两项复验通过。371 项数值及原因核对一致，含 144 个敏感性格。两次点格只能看到通用公式。随后由计算端提供逐年证据，详情展示授权输入、折现和终值（`c68e0e8`、`59b02f6`）。 |
| `586f513` | 8 | 5 | 21 | 53 | 逐年反查复验通过。年度图切期滚动阻塞导致五条失败，1440×805 和 1440×806 表现不同。另发现 Markdown 局部字号固定。随后保留绘图区布局空间并按正文比例调整表格、标题和代码字号（`6b6356c`、`4309b6d`）。 |
| `d6382e4` | 21 | 0 | 36 | 30 | 加入切期和字号回放。独立 Mac 从普通对话完成本机文件选择、确认和计算。14 组切期、76 个焦点位置及 22 px 阅读字号复验，前轮滚动问题未再出现。 |

各轮独立计数，旧版证据不递补本轮。第四轮在 macOS arm64、回环地址及临时账号下运行。模型替身按预设顺序请求产品提供的工具，后端实际处理文件、计算、版本、持久化和结果，浏览器走普通登录与聊天入口。桌面与窄屏使用独立实例，所有实例已清理。原始记录、截图和构建物保留在本地，不入库。

## 第四轮主要证据

经原生文件选择授权，在“仅在本机处理”中带入组合、报价、汇率、原报、订正和资产负债六份合成材料，仅勾选本机保存。桌面与 390×844 窄屏各在同一对话完成下列四轮。总额来自对合成输入的独立复算，界面按占比、变化和时点核对。

| 同一对话中的操作 | 港股占比 | 独立复算合计（CNY） |
| --- | ---: | ---: |
| 10:00 基准 B0 | 47.37% | 1,900.00 |
| 港股价格上调 10%，汇率不变 | 49.75% | 1,990.00 |
| 结束模拟，回到 B0 | 47.37% | 1,900.00 |
| 10:05 手动带入 B1 报价及汇率 | 48.14% | 1,928.20 |

- B1 由使用者选择快照。没有验证模拟中供应商推送或实时延迟。资产负债图四行权重为 50%、45%、15%、−10%。
- DCF 三情景每股 5.26、11.35、20.60。45 格及 198 行年度现金流独立复算一致。折现率 11%、永续增长率 2% 时为 9.95，结束后回到 11.35。
- 年度图 Y 的两次文字假设下，差额从 60 万变为 63 万，缺失年份保持空缺。确认研究草稿、显式保存和重新打开。此处未验证原件版本变更会自动更新研究档案。
- 年度图在 1440×805 和 1440×806 等尺寸验证切期、回底及焦点。字号 22 px 时标题约 26.71 px、表头和代码约 19.64 px、单元格约 21.21 px。物理触控及读屏实听仍待测。

## 如何判断财报订正是否关联

**实机确认了两个结果和旧值保留。** X 的半年累计 12 万减一季度 8 万得到 4 万，X 订正后用 11 万减 8 万得到 3 万。两次独立的 `financial_analysis` 计算各有结果标识和起始版本 1（`CalculationResults.stage`）。仅保存两个本机文件不会指明要续写哪一个研究档案。私有材料显式续接观察序列用的 `seriesRef`、来源订正、结果修订和研究档案版本各有自己的标识。不能从两张卡的版本号判定发生了覆盖或已建立关联。

**数据库验证了两种明确指定关联的路径。**

1. `SourceDatabaseTest.reconstructsEachClockAtBoundariesAndRetainsUncorrectedFields` 在临时库以显式 `SUPERSEDE` 验证 120→100，按公众、供应商、系统时点重建历史并保留未订正字段。
2. `ResearchDatabaseTest.originalRestatementIncompatibleAndPartialWithdrawal` 在同一研究标识、预期头版本 1 上追加订正。复查旧版仍为 4 万，新版为 3 万，变化只涉及衍生值和相关推断。不可比口径被拒绝，撤回一季度材料授权后两版都仅保留无关论据。第四轮后在同一产品代码的全新临时库单独补测，1 通过，0 失败、错误或跳过。

未发现上述版本处理存在可复现错误。实机未从原件经选择、显式续写到旧版回查走完全链，单季详情也未同时列出两个原值。仍保留 [F7](acceptance.md) 的界面与推断边界缺口。

## 构建和复现

本轮 Java 21、PostgreSQL 18.7、pgvector、本机 Chrome 和 Vite preview。候选清洁构建的 Maven `verify` 共 571 项，344 通过、227 跳过、0 失败或错误。隔离 PostgreSQL 的 11 类 76 项全部通过，包含空库启动、V126 到 V133 升级和迁移后就绪。前端类型检查与生产构建通过，保留大于 500 kB 的分块警告。对本轮 JAR 及 120 个前端文件的 121 条 SHA-256 记录逐项核对一致。不同命令覆盖可能重叠，各组数字不相加。

在无私有环境文件、已准备依赖及本机工具链的工作树根目录运行。先按[启动器说明](../../scripts/investment/README.md)核对前置条件。

```sh
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
mvn -o -B -ntp -f backend/pom.xml -Dpdfbox.fontcache=target verify
npm --prefix frontend run build
python3 -B scripts/investment/replay.py --smoke --case markdown annual dcf valuation research
python3 -B scripts/investment/replay.py --ui-smoke
python3 -B scripts/investment/replay.py --serve --case portfolio
```

前两种回放分别检查 API 和无头 Chrome。实机只用最后一条，按终端提示在临时地址登录，逐轮选择生成的合成文件并确认。更换 `filing`、`evidence`、`chart`、`annual`、`dcf`、`valuation`、`research`、`markdown` 时逐组重启。用 Ctrl+C 或本次打印的 STOP 路径结束，最长 45 分钟。不要记录临时口令。

以下命令单独复查同一档案订正，使用仓库临时库工具，退出时自动清理。若没有生成本次报告或测试跳过，不能计作通过。

```sh
JAVA_HOME="$(/usr/libexec/java_home -v 21)" python3 -B - <<'PY'
import sys, subprocess, time, tempfile
sys.path.insert(0,"scripts/replay-finance")
from database import cluster, verify_reports, TARGET, BACKEND
assert not (BACKEND/'.env.local').exists()
with cluster() as env, tempfile.TemporaryDirectory(dir=TARGET,prefix="revision-test-") as home:
    env.update(SERVER_ADDRESS='127.0.0.1',LINKMIND_MEMORY_DATABASE_TESTS='1')
    started=time.time_ns()
    subprocess.run(['mvn','-o','-B','-ntp','-Dtest=ResearchDatabaseTest#originalRestatementIncompatibleAndPartialWithdrawal',f'-DargLine="-Duser.home={home}"','-Dpdfbox.fontcache=target','test'],cwd=BACKEND,env=env,check=True)
    verify_reports(('ResearchDatabaseTest',),started)
PY
```

完整契约还要求实际供应商覆盖、授权与时效、真实模型、外部渠道、持续任务、独立权限回归、物理设备、读屏和性能等证据。这些没有从本次离线结果推定。逐条差距见[实机覆盖明细](coverage.md)。
