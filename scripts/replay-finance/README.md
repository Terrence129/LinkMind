# 独立回放

按 [验收方案](../../docs/finance/acceptance.md) 复验。所有输入为匿名合成数据。只在干净工作树、一次性数据库和专门的浏览器会话操作。不得导出真实账户资料、持仓、访问令牌或原始传输。验收证据留在受控位置，仓库只存合成输入与代码。

## 从仓库根目录运行

```sh
git rev-parse HEAD
git status --short
python3 -B scripts/replay-finance/matrix.py
python3 -B scripts/replay-finance/matrix.py P1 A13 D7 W7 UI9
python3 -B -m unittest discover -s scripts/replay-finance -p 'test_*.py' -v
python3 -B scripts/replay-finance/database.py
python3 -B scripts/replay-finance/contracts.py
python3 -B scripts/replay-finance/database.py --regression
python3 -B scripts/replay-finance/database.py --modules
python3 -B scripts/replay-finance/database.py --work
```

- `matrix.py --all` 逐条输出 JSONL。每行记录版本、夹具摘要、操作、判据和待填证据，每个变体起始均为 pending。执行方另存脱敏结果，按实际路径签收。未核实、受阻、跳过和失败分列。单个探针通过不更改整项状态。
- 使用 Python 3.10 以上、JDK 21、Maven 本机依赖缓存和带 `pg_config` 的 PostgreSQL。测试默认离线。若依赖缺失，保留错误。数据库脚本只连接自行创建的随机回环端口，校验 PID、数据目录和集群名称，启用 SCRAM，清除外部服务环境变量，退出时停止本次实例并回收目录。条件测试须有本次新生成的 Surefire 报告。
- 默认数据库命令只跑独立 `FinanceReplayTest`。先迁到 V126，放入合成旧消息，再验证 V127 至 V133 顺序、重跑、SQL 授权、范围委托视图、暂停代次、回滚和估值点。测试使用真实 Mapper 和计算工具。改用随机环境变量手工开启测试可能误指其他实例，请使用此脚本。
- `--regression` 单独启用原有 InputGuard、账号、渠道并发、记忆、估值、工作计划及读回执白名单。按报告列出 MemoryStore 的条件跳过。不要在整个 Maven 测试集上开启 `LINKMIND_CONCURRENCY_TESTS`，旧 WechatHostTest 直接引用 5432。
- `--modules` 另跑各实现包的 SQL、回环 HTTP 和 replay 配置的工作入口测试。数据库账号需同时从 `LINKMIND_DB_USER` 和 `LINKMIND_DB_PASSWORD` 读取。若测试写死空密码会收到 SCRAM 认证错误，应由测试拥有者修复。启动 replay 配置的测试会读取本地配置，只在无私人配置的干净检出运行。
- `--work` 聚焦配对私聊、Web 通知、CHAT 与 MAIN 授权差异、观察和升级。新 schema 必须能冷启动。启动错误阻断对应断言，已迁移库的结果单列。
- `contracts.py` 从上述本工作树的 Surefire 报告读取 classpath，使用刚编译的类。更新代码后先重新编译。独立探针只在临时目录编译。合入前可另用 `--snapshots`，只读取脚本列明的早期契约提交和夹具，需要本地有这些 Git 对象。该模式不能证明当前代码通过。
- `oracle.py` 用有理数从终值倒推，与逐笔正向现值交叉核对，最后一次按五成双舍入。现金流收益用独立解析根验算。六份历史回执按旧协议核对。预期不经被测程序生成。

## 四轮与持仓写入

```sh
python3 -B scripts/replay-finance/fixtures.py
```

命令在 `backend/target` 下新建专用目录。通过正常对话附件的本机导入入口选 P7-B0 组合快照。依次按 `inputs.json` 的一种表达询问。首轮隐藏，第二轮仅港股价格上涨一成，第三轮结束，最后再明确刷新。无实时许可时先核确切拒绝原因，再分别导入 B1-quote 报价和 B1-fx 汇率作为本人快照。两次市场输入都不得替换持仓。重复整套操作时另开同权限的空白隔离会话，用 P8-B0 将数量放大七倍。盲问只提供题面，独立预期和探针字段不可填入模型消息。

获准保存的合成持仓确认后、读版前，可在上述临时集群对应专用 schema 中一次执行 `position_guard.sql`。每轮前后读 `SELECT * FROM qa_position_state`，核验行数、排序摘要稳定、尝试数一直为零，另核持仓版本与交易、委托、出站计数。防护器会阻断全部写语句，含影响零行的更新。用独立负例验证回滚不会抹掉计数。撤销清理用独立副本。此探针自测不替代四轮实测，临时内存件另查落盘、日志与重启。

## 审计合成观测

`python3 -B scripts/replay-finance/audit.py MODE` 从标准输入读取不超过 8 MiB 的 UTF-8 内容。只在有权检查的合成会话使用。输出不回显原文，失败返回非零。它无法证明观察完整或来自目标设备。

- `markers` 检查文件名、正文、预览、引用、增量标记及常见编码。分别检查模型请求、首帧、日志、历史、辅助树、存储和文件各层。需先证实探针出现在受信输入。无命中不证明无泄漏。
- `text` 对本双仓实验的隐藏纯文本另查未批准数字、绝对金额、链接和句柄。图形区域、缓存、已知单项及可逆组合仍需另外检查。
- `hidden` 接收带 P7 与 P8 两个键的对象，各自是四个当轮活动详情，按提交顺序排列。校验绑定、版本、时点、列、证据、控件、比例精度和两份投影的差异。需分开保留经过授权的独立身份与版本核对，不能全局抹掉 UUID。过期历史、对照刷新和部分覆盖另按矩阵执行。
- `perf` 接收 `device browser points coldMs bundleDeltaBytes samples requests listenersAfterSwitch`。每个热样本含 `feedbackMs paintMs`，至少 30 次，以最近秩计算 p50 和 p95。请求计数含 `model source outstanding pending duplicate hiddenPolls`，其中在途与待发填观测峰值。记录冷加载、懒加载及基线包尺寸，分别复测切会话、长历史和拖动。合成页面耗时不可替代真实后端。
- `synthetic` 直接接收 `scripts/replay-turn-process.mjs` 生成的 `synthetic-timing.json`，从样本复算分位数并检查预览数、在途峰值和观察者回收。缺少真实网络与跨设备数据时保留缺口。
- `devices` 接收 `contexts hardware events`。contexts 中 A、B 为独立登录的匿名标记，hardware 取 `two-context` 或 `physical`，后者需另证设备。每个事件有同一观察时钟的 `atMs device action visible`。visible 表示操作后该设备是否仍展示旧敏感值。A 的 `reveal/renew` 另记请求起点 `requestStartMs`、服务端剩余可见期 `validForMs`、来源剩余时间 `expiresInMs`，扣除在途时间并按 15 秒封顶。B 每次单独执行 `hide/revoke/end` 之一。之后 A 的旧权限 `read/write` 都要记录服务器是否仍允许旧访问 `authorized`。按实测采集 `open observe late clear invalidated failedCheck offline freeze background resume back poll`，核对迟到详情、断网和后台恢复。一次追踪只检查一次失效。

最终签收还需证明运行提交、浏览器 URL、实际 API 目标端口、数据库隔离、原始消息及结果版、截图和真实操作。用独立受权目的地核对真实数据、模型与送达。缺少授权时保留未验收状态。
