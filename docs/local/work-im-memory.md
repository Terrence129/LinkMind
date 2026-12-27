# 事项、IM 和记忆联合验收

[跨模块验收](../acceptance.md) · [自动化回放](../agent/automation-verification.md) · [记忆验收](../memory/acceptance.md) · [隔离启动脚本](../../scripts/verify-joint)

本次候选分支为 `integrate/work-im-memory`。基线为本地 `main` 的 `4098c3094425caa84c19b90070a151efa4bbe6cb`。合并保留三条线的原始提交。前后端和迁移的最后一次实现变更在 `c6cfb6b`，端到端脚本在 `77ef6d8` 更新。以下结果仅适用于此轮本地合成验证。

## 在空白环境重跑

使用单独的干净 Git 工作树。在本机 Apple Silicon macOS 上，准备 JDK 21、Homebrew Python 3、Node 与 npm、PostgreSQL 18 和 pgvector、Chrome，以及已有的 Maven 和 npm 离线缓存。脚本使用 macOS 的 sandbox-exec 和本机回环地址。保留仓库根目录的 `.env.example` 模板。不要复制个人配置或数据库，脚本会拒绝根目录、前端和后端目录里的其他 `.env*` 文件。前端已有依赖时会复用，缺少依赖时使用锁文件离线安装。

```sh
scripts/verify-joint backend frontend
scripts/verify-joint im revise
scripts/verify-joint im-ui
scripts/verify-joint im-revocation-ui
scripts/verify-joint ui
scripts/verify-joint automation automation-memory
```

首次构建会清理此工作树的 backend/target。随后各项复用 JAR 和前端产物。每次命令创建独立 PostgreSQL 集群、随机端口和临时 HOME，退出时关闭服务。两条 IM 浏览器命令各自独立运行，Chrome 使用自身沙箱，浏览器测试拦截站外页面请求。终端打印截图目录或检查结果。重启场景主动中断自建的 Java 进程，日志中可能出现 `Killed: 9`。应核对后续断言和整条命令退出码。

手动查看时，在构建后执行 `scripts/verify-joint serve`。打开 `Local preview` 后的第一个网址，在空库注册临时账号。最后一个数字是独立后端端口。此入口没有真实模型密钥，翻译使用本机替身，关闭时按 Ctrl+C。它不会登录已有服务中的账号。

原候选分支验收时没有读取主仓的 .env，也没有使用指定的真实测试账号。当时前端 dev 命令和 IDE 配置未改，未在 IDE 内手动启动。合并后共享启动配置位于 [run dev](../../.run/run_dev.run.xml)，`.idea/` 仅保留在本机。

### 离线记忆评测

本机模型目录只用于校验和载入本地 E5、重排器及 Python 环境。以下示例假设工作树与原 LinkMind 仓库在同一目录下。评测使用 Homebrew 的 JDK，本次为 27.0.1。它独立执行 Maven clean package，会替换自己的构建输出，因此应在浏览器回放结束后运行，或使用单独的同版本工作树。

```sh
/usr/bin/env -i /opt/homebrew/bin/python3 -ISB -m unittest discover -s scripts/memory-lab -v
scripts/memory-lab/run --models ../LinkMind/.memory-models --seed 1218 --skip-scale --audit --compare docs/memory/evaluation-v1.json
scripts/memory-lab/run --models ../LinkMind/.memory-models --seed 1218 --audit
```

结果与合成调用记录在 target/memory-lab。冻结的 scripts/memory-lab/v1 目录与原候选 Git 树均为 `b8a53affbb7d168813ee23e1602c215b1a06f6a3`。保留原始评判标准和基线，不用本轮数据更新真值。

## 合并与修正

| 原分支 | 原提交 | 保留提交数 | 合并提交 | 数据库 |
| --- | --- | ---: | --- | --- |
| automation/integration | `4be26a1f9a9c8db38b6c7a9eb3b32d7cca0d1de9` | 81 | `501035d` | V136–141 |
| im/integration | `dbbe6d34c5eba4135518a1c1b8602d2b45fc7297` | 56 | `07b19eb` | V170–182 |
| eval/memory-lab | `31eb0d8689c3db57067fb5ffc773388336a59aa6` | 12 | `3c007b6` | 无新增迁移 |

三方合并没有文本冲突。前两条线同时改动 backend/pom.xml、ChannelTurns、InputGuard 和 StepContext。保留既有入口、调度和授权链，补齐共享代码中的来源与版本检查。Memory Lab 与前两条线没有同路径改动。

| 批次 | 变更与原因 |
| --- | --- |
| `332684b` | 首轮全测暴露非 UUID 的 Telegram 身份在 IM 查询里触发强转。调整比较，保留原渠道标识。 |
| `dd76415` | 可选事项、绑定和出队复用同一资格条件。校验本人、来源及事项版本，排除固定提醒。打开关联选择时更新选项，失效标题不再显示。 |
| `be3d11f` | V183 区分历史可见范围与当前事件的有效性。重新核验协作版本，将过期输入传递到依赖它的事项。 |
| `8767eba` | V184 重新选择 IM 来源时更新授权版本，保留遗忘排除所依赖的稳定标识。 |
| `6c81b81` · `c6cfb6b` | V185 和 V186 追踪失效的 IM 回执、衍生指令、草稿和固定交付。重新提供独立目标与时间后可继续新事项，旧结果仍跟随原始来源权限。 |
| `3b19600` · `0fd0925` · `f8f19db` · `77ef6d8` | 加入队列乱序、来源修订、独立端口、双 Agent 唤醒及迟到结果回放。 |
| `e70620d` · `50fa59f` | 增加隔离构建和预览、TypeScript 检查与服务退出处理。 |
| `269231c` | 兼容单独 IM 候选库。只有 V170–182 且 Flyway 验证失败时，才检查被跳过的迁移是否仅来自 V136–141。有限补迁仍由 Flyway 校验已执行文件，无全局乱序迁移或历史重写。 |

## 实际覆盖

### 迁移与后端

测试环境使用 JDK 21、PostgreSQL 18.7 和 pgvector 1.0.0。空库到 V186、含旧事项的 V126 升级、仅 IM 的 V182 补齐日历并重复启动均通过。后者用原 SQL 构建旧版，保留旧事项与房间，验证六条补迁和校验和。102 个测试类共 702 项，673 通过、29 跳过、0 失败、0 错误。IM 包 48 项全部执行。跳过包括财务回放 17、记忆模型和专项规模报告 6、唤醒压测 2、Telegram 外部探测 1、未安装微信进程组件 3。下列另跑的评测不计入 Maven 通过数。
### 时间与撤回

Chrome 通过对话使用两个本地模型协议替身，保存周四安排，主人改为周二，撤回原消息来源。单改时间或目标不能恢复权限。用独立依据重新确认两者后，检查实际周二日历，再将隔离库 next_at 提前到约 14 秒后。重启后重放三次旧请求均为 409。每种协议旧提醒 0，新提醒 1，固定任务 Worker 回合 0，独立事实仍可读取。另有完整遗忘与替换回放。WorkEntryDatabaseTest 将真实旧、新到期项按旧、旧、新、旧、新次序处理，分别断言 scheduled_for 与 recorded_at。未按自然周等待。
### 两人协作

实际后端账号分别控制同一部署的两个 Agent。覆盖双方私有时间、确认与变更、关联事项、撤权、拉黑、退群重入、断线恢复和回执查询。旧版本的委托、修改、发送、草稿审批与迟到回复不得获得新授权。独立来源继续有效，重新授权允许新委托。私有内容对其他用户不可见。故意等待后台模型返回时，实测人类 IM 耗时 6 毫秒、从开始到普通聊天完成 193 毫秒，人类消息没有触发模型。取消后放行后台响应，无旧报告送出。该数字为一次本机观察，不代表长期吞吐。
### 界面

前端 lint 使用 TypeScript 的未使用符号、参数和 switch 分支检查，生产构建通过，有大于 500 kB 的分块警告。Chrome 的 IM 主流程 19 组和撤权 4 组通过，覆盖离线草稿、明确复核后手动发送、消息重试、跨账号隔离和 320 像素窄屏。自动化界面用合成 API 在 320、390、760、761、1024、1440 像素验证。100 行筛选预热 3 次后采样 20 次，点击到界面更新的 p50 为 67 毫秒，p95 为 68 毫秒。另用实际后端回放冷启动、日历变更、暂停、恢复、重复操作、状态变化及无人登录时重启。
### 记忆

单元测试 27/27，跳过容量时 141/141，含容量 144/144。两次均无硬错误，无付费或真实生成调用。每轮有 24 次本地协议替身请求，126 次本地向量请求和 166 次本地重排请求。对照评测排序无变化，修订检索前三命中 59/62，历史检索 56/62。最终单独检索 9/11，合并背景 11/11。1 千、1 万、10 万条各 20/20，p95 分别为 32.65、19.22、145.55 毫秒。容量测试与后端测试有重叠，不宜当成稳定性能基准。

## 验证边界

本轮使用真实本地数据库、服务和无头 Chrome。模型响应为受控合成数据，验证工具边界和行为，不评价真实模型的语义能力。未连接外部日历、真实渠道、跨部署 Agent 或生产数据。尚待独立账号实机验收。

## 复核和接入

```sh
git log --first-parent --reverse --format='%H %s' 4098c30..HEAD
git diff --check 4098c30..HEAD
git status --short --branch
```

独立验收通过后，再在原仓复核当前分支、HEAD、工作区及暂存区。若仍是干净的原基线且本地目标仍为 main，可在目标分支执行 `git merge --ff-only integrate/work-im-memory`。若基线已有变化，先在另一独立工作树基于新目标合并并复验。原仓若有未提交内容或冲突，应保持原状并单独安排接入。本轮没有改动目标分支或推送。
