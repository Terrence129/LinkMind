# 到期任务的发现与锁竞争

测量边界是“从 PostgreSQL 取得一页候选事项”。调度提示、线程调度、每项领取事务、模型调用、外部投递和用户端显示均需另测。两种查询对照可重复运行，不连接线上模型。

## 实测条件

Java 21 与 PostgreSQL 18.7 运行于同一台 macOS 机器。两个合成账号分别有 4,000 和 1,000 个已授权事项。实验使用独立随机 schema，迁移到 V138。未提交的计时数据仅在同一 JDBC 连接可见。两组均使用 PreparedStatement，在计划器默认设置下运行。每档先更新到期比例并执行 ANALYZE，再交替运行两个版本，各预热 5 次，取 25 次样本的中位数与第 24 小值。主机同时有其他开发进程。数据对每次复现的行数、到期比例和授权范围做约束，UUID、计划器统计和并行负载会变化。

- 对照使用 [4735cd1 的查询](../../backend/src/test/resources/work-wakeups-baseline.sql)。先列出所有需处理的账号，再逐账号连接授权视图取最早 20 项。对照和候选查询使用同一组已迁移索引。
- 候选使用 [WorkMapper](../../backend/src/main/java/com/linkmind/conversation/work/WorkMapper.java) 的 maintenance 和 due。两个时间索引分别按时间和事项 ID 取至多 48 项，归并为一页。候选仅携带路由与版本信息，授权、目标和当前状态改在逐项领取的事务内核验。因此这里的差异包含推迟逐项核验的收益，不代表完整派发处理的加速比。

| 已到期数 | 对照行数 | 对照 p50 / p95 毫秒 | 候选行数 | 候选 p50 / p95 毫秒 |
|---:|---:|---:|---:|---:|
| 0 | 0 | 53.405 / 67.327 | 0 | 0.298 / 0.630 |
| 5 | 5 | 139.165 / 177.336 | 5 | 0.785 / 2.017 |
| 500 | 40 | 190.842 / 214.356 | 48 | 1.588 / 2.602 |
| 5,000 | 40 | 268.754 / 336.781 | 48 | 2.938 / 10.320 |

EXPLAIN ANALYZE 在四档都使用 work_schedule_due 与 work_alarm_due。时间规则分支实际读出 0、5、48、48 行。单独一页的数据库执行时间分别为 0.024、1.752、0.610、0.777 毫秒，只有一次样本，不含查询规划和另一条维护查询。

## 运行边界

[WorkWakeups](../../backend/src/main/java/com/linkmind/conversation/work/WorkWakeups.java) 在本机事务提交后接收最早到期提示。空闲时每两秒做索引兜底。连续积压时每轮最多处理 24 个候选，同账号最多 8 个，按页内账号轮流处理。单轮扫描固定时间上界以避免持续新增任务挤占旧任务。仅保留翻页位置，进程重启可直接从头扫描。较晚账号遇到整页更早的同一账号事项时仍要等待翻页，尚未验证极端租户倾斜下的最大延迟。

Spring 虚拟线程调度器使用共享线程运行固定延迟任务，耗时任务可能拖慢其他定时器。[Spring 调度文档](https://docs.spring.io/spring-framework/reference/integration/scheduling.html)建议在该模式下使用固定频率。这里每 200 毫秒唤起一次轻量检查，每个实例只允许一轮在途。数据库锁被占用时，完整扫描后的重试间隔从 200 毫秒逐步增加到两秒。

[数据库测试](../../backend/src/test/java/com/linkmind/conversation/work/WorkWakeupsDatabaseTest.java) 在 57 个合成事项中锁住前 55 个 Worker。跳过这些锁时，同账号第 56 项和下一账号第 57 项先完成。对同一条已锁记录，原 FOR UPDATE 在设置 250 毫秒超时后以 55P03 退出，实测 255.6 毫秒。新查询在 1.1 毫秒内返回未取得锁。释放后 3 个并发客户端重复提交同一页的 48 个候选，另有原调度器运行。最终仅有 57 条运行记录、57 个结果，从解锁到验证完成约 982 毫秒。该结果含重扫与等待时间。每次处理按 MAIN、来源会话、Worker 顺序尝试行锁，遇到占用直接退出事务。原先的唯一槽位约束、版本校验和消费事务负责去重。

## 复现

只在隔离的本地 PostgreSQL 服务执行。端口必须避开 5432，账号需能在测试库创建临时 schema。以下命令从仓库根目录运行，沿用环境中预先配置的测试账号密码。

```sh
cd backend
export LINKMIND_DB_PORT=58438 LINKMIND_DB_NAME=linkmind_demo LINKMIND_DB_USER=lm_automation
export LINKMIND_CONCURRENCY_TESTS=1 LINKMIND_WAKEUP_BENCHMARK=1
./mvnw -B -Dtest=WorkWakeupsDatabaseTest test
```

输出中 WAKE_SCAN 是 JDBC 计时，WAKE_PLAN 是单页执行计划摘要，WAKE_LOCK 是锁竞争与重复领取的日志。默认不设置 LINKMIND_WAKEUP_BENCHMARK 时跳过耗时对照，仍可独立运行冷启动和锁测试。

## 一次领取执行几条 SQL

[WorkEntryDatabaseTest](../../backend/src/test/java/com/linkmind/conversation/work/WorkEntryDatabaseTest.java) 在单独的测试上下文统计当前测试线程上 MyBatis 调用 StatementHandler.prepare 的次数，不记录参数。每个样本都从真实 Web 范围的合成委托开始，临时调整第一次到期时刻。测量完回滚整个事务。这样可以分别核对固定正文已写入和动态委托已排队，不实际触发模型。

在独立的 Java 21 回归中，先做 5 次预热，再保留 20 次样本。一次到期索引与维护查询共准备 2 条 SQL。处理同一账号的一次私有固定提醒需要 12 条，动态检查需要 23 条。对应的领取路径 P50 / P95 为 2.463 / 5.595 和 2.992 / 17.749 毫秒。计时从 WorkInbox.wake 开始到返回结束，已经处在外层测试事务中。没有计入独立提交、外层账号状态复核、连接初始化、存储函数内部语句、网络和后续模型轮次。此处使用更新后权限检查的测试树，未采用真实外发。

在相同测试环境变量下，运行以下命令可得到 WAKE_CLAIM。按查询类型和具体授权区分样本，不把本次计数当作所有渠道的固定上限。

```sh
LINKMIND_WAKEUP_BENCHMARK=1 ./mvnw -B -Dtest=WorkEntryDatabaseTest#countStatementsForSingleOwnerClaimsWithoutRunningAModel test
```

## 最终源码复跑

在 `fd8f3d4` 上完整执行 verify 并开启两组测量。临时数据库相同，schema 全新，此时其他回放已经退出。扫描数仍为 2，固定和动态每次分别准备 12 和 23 条语句，领取 P50 / P95 分别为 1.111 / 1.473 和 2.793 / 18.449 毫秒。行锁超时对照 252.6 毫秒，跳过锁 0.5 毫秒。三路并发重扫后仍为 57 个不同结果，耗时 1293 毫秒。重复样本差异较大，尤其要区分计划器和数据库缓存的影响。

| 已到期数 | 旧查询 P50 / P95 毫秒 | 候选页 P50 / P95 毫秒 |
| ---: | ---: | ---: |
| 0 | 47.848 / 70.300 | 0.251 / 0.458 |
| 5 | 113.373 / 116.654 | 0.551 / 0.694 |
| 500 | 118.621 / 121.743 | 0.664 / 0.821 |
| 5,000 | 125.663 / 128.953 | 0.617 / 0.758 |
