# 自动化独立复验

[设计与授权](automation.md) · [到期队列和锁竞争](automation-wakeup-benchmark.md) · [前台聊天与后台交付](automation-performance.md)

## 隔离启动

用 Java 21、Node、Chromium、PostgreSQL 18 和 pgvector。以下命令从仓库根目录运行，使用新的临时集群。不要连接日常库。选择空闲的回环端口，沿用与后端相同的数据库名。若上一轮专用库仍在运行，另选端口。性能脚本为防误用，另有固定端口校验。

```sh
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
export LINKMIND_DB_PORT=58438 LINKMIND_DB_USER=lm_automation LINKMIND_DB_NAME=linkmind_demo
export LINKMIND_DB_PASSWORD=''
export PGUSER="$LINKMIND_DB_USER" PGPORT="$LINKMIND_DB_PORT" PGHOST=127.0.0.1
qa="$(mktemp -d /tmp/linkmind-automation-qa.XXXXXXXX)"
initdb -D "$qa/db" -U "$PGUSER" -A trust --locale=C -E UTF8
pg_ctl -D "$qa/db" -l "$qa/db.log" -o "-p $PGPORT -h $PGHOST -k $qa" -w start
createdb linkmind_demo
psql -X -d linkmind_demo -v ON_ERROR_STOP=1 -c 'CREATE EXTENSION vector'
export LINKMIND_CONCURRENCY_TESTS=1 LINKMIND_ACCOUNT_TESTS=1 LINKMIND_MEMORY_DATABASE_TESTS=1
export LINKMIND_WAKEUP_BENCHMARK=1
export LINKMIND_MEMORY_TEST_SCHEMA="memory_test_$(openssl rand -hex 16)"
(cd backend && ./mvnw verify)
npm --prefix frontend ci
npm --prefix frontend run build
export LINKMIND_REPLAY_JAR="$PWD/backend/target/linkmind-backend-0.0.1-SNAPSHOT.jar"
export LINKMIND_REPLAY_WEB_PORT=56141 LINKMIND_REPLAY_HTTP_PORT=58141 LINKMIND_REPLAY_FIXTURE_PORT=59141
```

这是仅存合成数据的短时本机实例。trust 允许本机进程访问，不能开放到非回环地址。若设备多人共用，请自行改用受保护的 PostgreSQL 实例。回放使用锁定的 playwright-core 和已安装的 Chromium，可用 LINKMIND_CHROMIUM 指向浏览器可执行文件。无需供应商 API 密钥。

```sh
run_automation_replay() (
    set -eu
    schema="qa_$(openssl rand -hex 10)"
    psql -X -d linkmind_demo -v ON_ERROR_STOP=1 -c "CREATE SCHEMA $schema"
    export PGOPTIONS="-c search_path=$schema"
    export SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:$PGPORT/linkmind_demo?currentSchema=$schema"
    export LINKMIND_REPLAY_PART="$1"
    export LINKMIND_REPLAY_NAMESPACE="$(node -e 'console.log(crypto.randomUUID())')"
    ./scripts/run-conversation-replay.sh --delivery
)
run_automation_replay automation
run_automation_replay automation-memory
run_automation_replay worker-memory
run_automation_replay runtime-contracts
run_automation_replay work-controls
node scripts/replay-automation-ui.mjs
node scripts/replay-turn-process.mjs
python3 scripts/replay-wechat.py --isolated --owner --owner-delivery --scheduled-restart
python3 scripts/replay-wechat.py --isolated --owner --owner-delivery --scheduled-unknown
pg_ctl -D "$qa/db" -m fast -w stop
```

每轮用独立 schema 和随机账号，串行执行。automation 需要第一轮数据库中没有已有日历。它会强制终止自己启动的后端再拉起，无人登录期间只读 SQL 观察结果。shell 可能在退出时显示原进程 Killed: 9，成功需同时核对脚本退出码、两组报告、持久实例和结果。服务健康检查最多等 45 秒，业务完成断言仍单独计时，不能把超时当作静默。

## 验证边界

- 受控模型按指定次序发工具提案，覆盖两种协议、同义输入、切换提供方、错误占位符被拒后纠正和控制面行为。不能证明真实模型在未知说法下的泛化率。一次早期获准的合成真模型测试能创建、改期和暂停，切换后的恢复提案含字符串占位符并超时。后续只使用本机夹具。真实模型恢复是否改善尚未验证。
- 原生 Safari 在本机测试站点实际操作过新建、菜单、暂停、恢复、立即运行、仅移一次、刷新、回原输入框修改和撤回。使用合成用户与本机模型。修复了页面在后台打开时首次不读取的问题。较晚补的草稿失效、断网响应丢失、键盘还焦、窄屏和深色由 Chromium 回放覆盖。无真实移动终端或读屏器结果。
- 模拟外部平台返回 ACCEPTED 只能证明接收端接受了消息，不推断人已读或同意。对外部接收方不承诺跨故障恰好一次。不可确认的派发保留 UNKNOWN。多人确认的含义交给模型，服务端核验事件、作者、订阅、计划版本和依据归属，不从文本猜发件人。
- 外部事件、轮询只使用已授权的连接范围。来源不提供完整历史时不能证明离线期间无变化。时区、漏跑和停机以受控日期、隔离数据库和本机进程重启验证，未作生产长稳、真实多地域集群或真实平台联调。

## 2026-12-26 实测与反例

独立目录打包，所有数据库测试均使用回环 58438 上的合成身份和隔离 schema。各阶段均核对 Git 文件差异和实际运行 JAR。性能数据以单独报告中的版本为准。

| 探针 | 观察与修正 |
| --- | --- |
| 冷启动仅有一次性自主唤醒 | 旧实现重启 30 秒后仍未消费，访问工作区才交付。候选在首次冷启动前断言日程表为空，强制退出后不打开浏览器，Worker 等待转为完成，只有一个结果 |
| 提醒和跨协议控制 | 每天提醒三次，改动第一次，切换模型提供方，暂停和恢复，两个同操作 ID 的立即运行请求仅写一份，旧版本新 ID 返回 409，其他身份返回 404。错误占位符尝试被拒，纠正后的恢复只推进一次版本 |
| 条件 | 完整命中、再次命中、覆盖不足、仍命中、解除、重新命中并结束，六条判断、两份通知。中间未能确认时不重置之前的命中 |
| 改口和记忆 | 用实际 memory_get 回执创建旧任务，改日并撤销旧事实。仅换正文仍无权，重新指定完整时间后恢复同一私人固定提醒。旧时刻经过，未产生旧实例。三次迟到请求均为 409，只有一份新结果，原题和旧回执不复现。无关事实用独立的查询回执核实 |
| 真实执行路径的模拟渠道 | 模拟微信的重启投递、固定群回报、暂停、恢复、立即执行和撤销通过。独立 Notice 测试从 ChannelInbox 到提案、领取、派发复核和回执。相同来信同目标同正文只有一份，正文不同可独立发送。已派发后撤销保留实际回执，未知状态不能从队列再次领取 |
| 模型输入和授权计划 | 早期候选在 16 秒内仅交付 11/14 项。随后一轮虽已全部交付，忙时聊天 P95 仍为 2291.7 毫秒，差于旧版的 1443.1 毫秒。采样指向持有会话锁时反复规划的渠道与上下文查询。缩小规划范围后，候选 E 实测 P95 为 623 毫秒。详见[负载与限制](automation-performance.md) |
| 数据库语义对照 | 针对同一合成 CHAT，使用旧、新 MyBatis 片段，双向 EXCEPT ALL 没有差集。隔离库上两次预热后各测十次，recoveryCandidates、turnAccess、listModelContext 的单次规划时间中位数分别由 170.376、41.166、86.708 降至 3.602、0.952、11.060 毫秒。该组是有其他进程争用的冷连接 EXPLAIN，不能代替实际连接池结果 |

### 与其他开发线接合

基线 `4098c309`，本线使用 V136 至 V141。首次对照 Network `b27dc30` 的 V170 至 V179，未占用相同编号。四个重叠文件为 backend/pom.xml、ChannelTurns、InputGuard、StepContext。发现 ChannelTurns 构造器冲突后，把对新增来源和回复权限的检查集中在 WorkInbox，避免 ChannelTurns 直接操作事项触发器。重新用临时文件做只读三方文本检查，四处均无冲突。Memory Lab `31eb0d8` 在该次检查没有覆盖本线文件。尚未合并或验证组合构建，仍须联测本地房间受众、当前绑定版本、事项输入修订、记忆材料与外部派发。

### 一次失败如何收敛

最初在交付后沿用模型读记忆的 ACTIVE 条件，导致 Worker 结束后，即使授权仍有效，用户也看不到私人报告。受控事件回放抓到了这次回归。现在只有已经交付给本人的 Web 报告可以核对当时共享的字段。检查仍绑定本人、该事项、当前有效修订、原字段值、授权期限、来源片段和排除记录。这个入口不授权再次调用模型或向平台发送。同一条合成报告在完成后本人可见、模型不可复用，随后撤权时正文不可见，交付行仍存在。两个模型协议都验证了修订后发送、撤回后不带原字段、同事件并发两次只交付一份。性能对照 E 先于这项仅涉及已发布报告的读取修复。

### 初次提交独立验收前的浏览器和集成结果

后端和测试源码为 `fd8f3d451e6ed8203cefa551907f594c6b42fdb7` 下的 `backend/src`，与各自临时构建目录逐文件比对一致。合成浏览器回放包 SHA-256 为 `5b932e5f936fac68d2e88bcd720c911d5a28be300f5e55bec103a0f0e77bfabf`。前端 Git tree 为 `84616559e7d402f188a74249ec0f6668cbb0c920`。

| 入口 | 本轮观察 |
| --- | --- |
| automation | 两种协议均通过。无人登录的独立闹钟在到期后约 3.10 秒和 3.30 秒观测到结果，启动前分别有 0 和 3 个日历。每个一次性固定提醒只写入一份 |
| automation-memory | 两种协议均通过，实际跨过原时刻后仍只有重新指定的新结果 |
| worker-memory | 两种协议分别验证给 Worker 的字段被修订、撤权、完成后撤权。未将未授权的同句私人原因发给模型 |
| runtime-contracts | 两种协议均通过。原消息待答、隔离、缺少报告的中断与恢复、最后一步交付、限定查询及自主唤醒 |
| work-controls | 两种协议均通过。多事项控制、排队、调整顺序、暂停与后续执行 |
| 微信隔离回放 | 6 项通过。重启后无需打开工作区，模拟接收端一次投递，延迟 3.58 秒。固定群回报立即执行时无模型推理 |
| 前端 | 构建和两组 Chromium 回放通过。页面宽度覆盖 320、390、760、761、1024、1440，100 项本地点击到可见 DOM 的中位数约 66 毫秒。Vite 仍报告大分包提示 |

Java 21.0.4 运行 Maven verify，启用并发、账号、记忆数据库和唤醒基准。共 628 项，601 项通过，失败 0，错误 0，跳过 27。跳过分布为 MemoryStoreTest 6、WechatHostTest 1、WechatProcessTest 2、TelegramTest 1、FinanceReplayTest 17。未启用这些单独的环境或规模开关，不计作通过。真实模型此前的恢复失败、外部平台与跨线联合验收仍按上面的边界记录。

## 独立验收退回后的复验 · 2026-12-26

退回版本 `c7f60f6`。本次使用 `008ff6db84c3a855bfb7424ab2ff9a3e5447f45f` 的后端和前端，测试源码随项目保留。回放 JAR 的 SHA-256 为 `30342f20d4146da69549b393bfa25098b378b866f2c3241820a9fe99dda3d237`。前端 Git tree 为 `57bc11589186128bf1675d3cc1cc7d46c1b234a1`。重新执行了以下核验，全部是本地合成身份和受控模型。没有使用个人连接、真实渠道、付费推理或其他开发线的运行环境。

### 授权与确认

独立验收的原始补丁 `extra-tests.patch` SHA-256 为 `c2fad1acd05d8c82b3683c170471afc8b4c53db2e2a395f1ae7a4aa684e339ae`。上轮 2 项通过、3 项失败。本次在临时副本不修改补丁直接执行，5 项通过，零跳过。补丁未加入正式用例数。复跑时先按上文准备专用库，并在停库前从仓库根目录运行以下命令。REPORT_DIR 指向本机独立验收的 proof 目录。

```sh
(
    set -eu
    export QA="$(mktemp -d /tmp/linkmind-original-probe.XXXXXXXX)"
    mkdir "$QA/backend" "$QA/proof"
    cp -R backend/src backend/.mvn backend/pom.xml backend/mvnw "$QA/backend/"
    cd "$QA"
    git apply --check "$REPORT_DIR/extra-tests.patch"
    git apply "$REPORT_DIR/extra-tests.patch"
    cd backend
    ./mvnw -o -B '-Dtest=WorkEntryDatabaseTest#eva*' test
)
```

| 原反例 | 本次观测 |
| --- | --- |
| 用户停用群聊后，首次读取仍见旧报告 | 停用与初次读取分两个事务执行。新登录后本人可读事项状态，详情、活动列表、原对话及模型均无报告正文，撤权后立即运行返回 409，其他身份读取返回 404。Chrome 159.0.8154.113 的三个全新浏览器上下文还各查了全部与单项活动记录，共五个 HTTP 入口。洛杉矶设备时区下，1280 和 390 像素浅色视口及 320 像素深色窄屏的活动详情、原对话、刷新均不含测试字样。另用 Computer Use 在修订期间实际查看原对话及活动记录。缓存中用户已取得的副本不受此结论覆盖 |
| 模型在改期后声称完成，但无新确认 | 旧依据和空数组都得到 SKIPPED / CHECK_CURRENT_EVIDENCE，交付 0。重放改期前的事件无新输入。新版本有效证据使事项完成，交付 1。补丁使用未显式登记成员的仅事件来源。项目另测指定两位成员、缺失其中一人、错误作者或会话、未核验身份、旧轮次、过期来件、重复消费和手动假冒截止点。尝试把接收确认的订阅升级为代回复，拒绝且不改变事项版本 |
| 改期后新旧规则并列，键盘和窄屏不便 | 生效时区与次数优先，原话折叠。Worker 同时取得当前计划和调整后的时点。手动历史不再重复原定时刻，菜单关闭后等待按钮可用再还焦。独立前端夹具的任务回放 6 档、对话回放 21 项通过。覆盖相同版本撤权、慢响应、切页、恢复联网、引用和未发送草稿。100 项本地筛选到 DOM 可见 P50 / P95 为 67 / 68 毫秒。构建仍有大于 500 kB 的分包提示 |

### 综合回归

- Java 21.0.4 离线 Maven verify 共 642 项，615 项通过，失败和错误均为零。跳过 27 项，分布与上轮相同。与初次验收相比新增 14 项。新增的 HTTP 测试最初提交到了共享测试 schema，干扰了其他用例。改成单独的服务实例与 schema 后再跑全部用例。
- 三个扫描者取得 57 个唯一结果，用时 1338 毫秒。锁等待对照 253.5 毫秒，跳过被锁行 0.3 毫秒。到期数量为 0、5、500 和 5000 时，旧扫描 P95 为 71.860、94.055、190.005 和 154.018 毫秒，分页查询为 0.635、0.878、1.293 和 1.433 毫秒。该回归同时有其他测试运行，两种查询的返回单位和上限不同，不能据此换算单用户吞吐或线上时延。
- Chrome 回放用两种协议分别核对冷启动和记忆改口。首次重启前日历数量分别为 0 和 3，未登录时分别在到期后约 2371 和 1261 毫秒观察到自主唤醒结果。逐项 SQL 核对了固定提醒每项一份结果、零 Worker 模型调用。改日并撤销旧记忆后，旧提醒零份，新提醒一份，未丢失无关事实。变化通知每种协议各 6 次检查、2 次实际交付，部分覆盖没有重置此前命中状态。Worker 私人记忆的修订、撤销、已完成后撤销也通过。
- 多事项控制和中断恢复分别通过两种协议。核对了切换模型、引用版本、旧操作号重投、原对话定位、隔离历史、漏交报告后的恢复和限定范围查询。五组回放各自的启动日志记录了同一份 JAR 校验值。
- 模拟微信端两组各 6 项通过。接收端在重启后收到一次定时回报，延迟约 3.61 秒。另一组接收端先接收再断开连接，系统记录 UNKNOWN，重启并重复相同操作号三次仍只有一条运行、一笔平台提交、零次新增模型调用。
- [同堆交叉对照与第五轮复测](automation-performance.md)使用冻结的前端与测量脚本。第五轮的后端为 `3d5fd09`，早于 `008ff6d` 对编辑来源和交回事项的权限查询整理。未复测这两处的性能。忙时 RSS 增量没有稳定复现，固定和动态任务的交付 P95 在第五轮更高。短测不能排除长期增长或生产容量风险。

## 第二轮独立复验退回后的修复 · 2026-12-26

退回版本 `34e78d1`。本轮生产代码和测试冻结在 `24d3e3de27fd6ab1792182d0f6463aad6606b561`。后端源码树 `55052dfa017a83a47013ce4f94daae56ba635ab3`，前端树 `939d0c2f50b9c77247d38f4e5def6b6bc9af52c5`，回放 JAR 的 SHA-256 为 `ca3dcc62193832ab8a0a86d2ada38cedcb7889fb896862c0090cabc649c50a40`。新增 V141，V140 及以前的脚本未改。设计见[从每次读取追溯授权](automation.md#从每次读取追溯授权)。

### 复现与对照

先按上文启动隔离库。将 REPORT_DIR 设为第二轮独立报告的 proof 绝对目录。分别用两个空目录执行上文第一份补丁的步骤和下面的命令。两份补丁会修改同一测试文件，避免叠加。测试使用合成身份和本地服务。

```sh
(
    set -eu
    unset RA_HOLD
    export QA="$(mktemp -d /tmp/linkmind-second-probe.XXXXXXXX)"
    mkdir "$QA/backend" "$QA/proof"
    cp -R backend/src backend/.mvn backend/pom.xml backend/mvnw "$QA/backend/"
    cd "$QA"
    git apply --check "$REPORT_DIR/second-tests.patch"
    git apply "$REPORT_DIR/second-tests.patch"
    cd backend
    ./mvnw -o -B '-Dtest=WorkEntryDatabaseTest#second*' test
)
```

第二份补丁在退回版本上 6 项中失败 3 项。冻结代码分别通过原补丁 5/5 和第二份补丁 6/6。没有修改独立断言。用例按补丁单独统计，不计入项目 verify。

| 场景 | 修复前 | 修复后 |
| --- | --- | --- |
| 无群消息，登记后停用连接 | 事项详情已隐藏成员，原对话、单轮、搜索、回执和模型仍可见。重连后仍可见 | 撤权前主动验证同一成员可见。停用、重连后五个 HTTP 读取及回执、操作复用、模型和事件投影均不可见 |
| 同一事项先完成一份报告及摘要，再撤回第二条来信 | 第一份报告仍有权读取，原读取和摘要却一并丢失 | 原读取、摘要在原对话、单轮和搜索仍在。第二份内容受限，重新读取可用独立材料。依赖两份材料的派生内容受限 |
| 完整撤权，另有独立事项 | 检查隔离是否过宽或过窄 | 11 个 HTTP 入口中 10 个在撤权前含测试正文，停用和重连后均为 0。独立事项仍可见，模型、上下文和事件流不含被撤回的派生结果 |

项目新增六项数据库测试。覆盖两处成员来源均无事件，空范围逐步增减、重订和轮换回复权限，交错来信及独立再读取，Worker 仅从上下文得知成员，空依据经上一轮判断传播，以及从 V140 迁移两份真实回执。迁移保留两份原记录，仅限制无法证明原订阅的一份。另复跑旧升级和成员条件门禁。旧数据在生成时未留存的隐式依赖无法事后完全证明。

### 实际入口

- Chrome 159.0.8154.113 加载生产构建，API 转发到隔离 Spring 和 PostgreSQL。仅在临时测试副本加入浏览器等待点，分别观察无来信场景在停用前、停用后、重连后，以及保留独立摘要场景在撤回前后。检查八种 API 读取、已打开的对话和活动页、打开中的搜索。每次权限变化后另起全新上下文登录，核对对话、刷新、活动和搜索，视口宽 1280、390 和 320 像素，含深色和洛杉矶时区。首次驱动误拦产品介绍请求且早于活动轮询检查，改为允许该本地请求并等待实际 DOM 更新。
- 另用 Computer Use 手动在 Chrome 新登录。第一次沿用原端口 58924 被来源校验拒绝，改用补丁接受的 5173 后通过。原对话保留用户输入“检查公开版本”，活动详情显示“待授权”和“来源或授权已失效”，未显示已撤成员，搜索“引用摘要”无匹配。退出登录。已收到的副本不能远程收回，前台页面在下一次读取才得知变化。
- 前端生产构建通过，有大于 500 kB 的分包提示。独立页面夹具通过任务回放 6 档和对话回放 22 项，覆盖失效时的按下快照、晚响应和仍有权限的命中。搜索有结果且可见时还会在约 30 秒后重新检查未打开的对话。

### 回归与范围

- Java 21 离线 Maven verify 648 项中通过 621，失败、错误均为 0。跳过 MemoryStoreTest 6、WechatHostTest 1、WechatProcessTest 2、TelegramTest 1 和 FinanceReplayTest 17。三个并发扫描者取得 57 个唯一结果，用时 419.2 毫秒。锁等待对照 252.4 毫秒，跳过锁定行 0.4 毫秒。没有重做长时内存与容量对照。
- 用两种本地协议替身分别跑 automation、automation-memory 和 worker-memory。强制终止进程再重启为回放的一部分。无人登录的冷启动在到期后约 1948 和 1288 毫秒观察到结果，前者没有其他日历。隔离库 14 件事项中，6 件固定提醒各交付一份，Worker 模型调用为零。两次记忆改口回放均为旧提醒零份，新提醒一份，无关事实保留。每种协议六次条件检查仅交付两次，覆盖部分时保持静默，解除后重新命中。外部通知记录为零。
- 与 Network `dbbe6d3` 的 V170 至 V182 无同号迁移。四个共改文件只读三方检查无文本冲突，Memory Lab `31eb0d8` 无共改文件。未合并、未推送。没有使用真实账户、外部频道或付费模型。未验证三线合并运行、线上吞吐、物理手机及读屏器。

## 第三轮独立复验退回后的修复 · 2026-12-26

退回版本 `bebad7a`，候选生产和测试源码 `1f26b719171cef4ea521827b34996c6aa235f60d`。前端树 `d2d8025bcbc8c1a6f7d51ecfa7002d90e1f66a67`，后端源码树 `42faeca1baf8577e576255c16837f19d5cf779df`。沿用 V141，未改迁移。设计见[已打开对话的可见性](automation.md#已打开对话的可见性)。

### 独立反例与正控

按第三轮报告的 harness/live.patch 建立独立测试副本。使用原始 cache.mjs、check-cache.py 与 Chrome 159，回环 Vite Preview 提供生产构建，API 接到临时 Spring 和 PostgreSQL。390 像素浅色测登记，390 像素深色测移除来源。两次均在真实服务端修改授权，保持原对话前台打开。这里的“历史”仅统计页面自动读 messages 成功的响应，旁路校验另计。

| 场景 | 退回版本现场复现 | 新版本首次检查 | 离线再联网 |
| --- | --- | --- | --- |
| 只登记成员，未读取事项，未收到来信 | 33 秒 32 次轮询，历史重读 0，摘要和推理仍显示 | 3.2 秒时 4 次轮询，历史重读 1，两处都已清退 | 旧版仍显示，新版保持清退 |
| 同一事项 A 与 B 两处来源，仅移除 B | 33 秒 33 次轮询，历史重读 0，B 的摘要和推理仍显示 | 3.2 秒时 3 次轮询，历史重读 1，两处都已清退 | 两版均清退 |

原断言在退回版本有 3 个失败观察点，新版为 0。撤权前可读、撤权后整页刷新、重授再刷新均符合预期。独立摘要的保留还用上一轮 no-event、history 两组原入口重放核对，共 54 张截图，含 1280、390 和 320 像素的全新浏览器上下文。

另在临时驱动中延长稳定观察，并在浏览器每帧检查摘要和推理同时消失的时间。起点是驱动允许服务端更改权限，包含测试线程最多 500 毫秒等待和下一次任务轮询。登记场景 1138 毫秒，移除 B 场景 1193 毫秒。在驱动读到首次带失效标识的任务响应后，分别约 3 和 12 毫秒观察到清退。新历史响应分别在起点后 1183 和 1220 毫秒读完。每场撤权前 6 次、撤权后 8 次任务读取，历史仅首次读取及撤权重读各一次。两组各为一个本机样本，驱动和渲染时钟有采样误差，不能推算线上分位数。

Computer Use 另开 Chrome 通过正常登录页输入合成账户，展开登记回执和思考过程，留下未发送草稿。另端停用时原页无需刷新，成员摘要和推理消失，回执变为“详情目前不可查看”。用户原话、草稿和输入焦点保留。经“在活动中查看”和“打开原对话”往返，仍显示失效且草稿在。退出再用第二个合成账号登录，未见上一个账号的沟通内容、任务或草稿，随后退出。

### 复跑与边界

- 按上文使用全新临时库。三份独立测试补丁各在一个干净副本应用，第三份为 `third-tests.patch`，用 `./mvnw -o -B '-Dtest=WorkEntryDatabaseTest#third*' test`。依次通过 5、6、4 项，单独计数。Java 21 离线 verify 包括 HTTP 两个响应头一致性、无事件撤权、重订与多次部分撤回，648 项中通过 621，零失败、零错误，跳过 27 项与上轮相同。
- 独立浏览器验证按第三轮报告的目录说明准备 QA/tree、QA/live 和 QA/proof。只给 live 的测试文件应用 `harness/live.patch`，设置 QA、隔离数据库和回环端口。测试来源为 127.0.0.1 的 65001 端口，先确认空闲。从 QA/tree 运行 `bash ../live.sh registration remove`，再运行 `python3 ../proof/check-cache.py`。本轮将脚本的数据库目录校验指向这次专用集群，未放宽校验。延长采样时另建临时目录，使用证据包的 browser/timing/cache.mjs，原检查器不变。
- 构建通过，Vite 仍提示部分分包超过 500 kB。页面夹具 `node scripts/replay-turn-process.mjs` 通过 27 项，`node scripts/replay-automation-ui.mjs` 通过 6 档。首版模拟离线会多发一次历史读取，现由挂起逻辑统一在恢复时读取。测试还覆盖持有旧历史、来回切页、管理和调整计划回执、空任务页只改响应头、两次连续失效、旧回复流、附件、引用、草稿、焦点和稳定轮询。
- 使用同一个离线构建 JAR 跑 automation、automation-memory 和 worker-memory，各含 OpenAI、DeepSeek 本地协议替身。无人登录启动时分别在到期后约 2296 和 2290 毫秒观察到结果。两次记忆改口都保留了无关事实，旧提醒没有交付，新提醒各一次。回放按设计强制中断再恢复。SQL 核对 14 件事项，6 件固定提醒各交付一次，Worker 模型调用为零，2 个条件任务各检查 6 次只交付 2 次，外部通知为零。
- Network `dbbe6d3` 与 Memory Lab `31eb0d8` 的只读三方文本检查无新增冲突。没有跑组合部署、真实渠道、付费模型、物理手机、读屏器或长时间负载。新的查询在现有轮询中计算权限变化，超长回执历史的成本未单独量化。浏览器已经取得的独立副本无法远程擦除。
