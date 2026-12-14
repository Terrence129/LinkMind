# LinkMind 内置微信

用户只运行 LinkMind。在「Channel → 微信」用独立助手号扫码、核对身份，默认只手动聊天。按需开启接待、配对和其他权限。微信组件仅支持 macOS arm64，当前不提供其他平台的二进制。[产品范围、交接规则和实机验收](../../docs/channel/wechat-client.md)

## 制作含微信的后端

从仓库根目录运行。构建机使用 Python 3.12、Rust 1.93.1、CMake、Xcode 命令行工具和 JDK 21。准备上游 Git 对象和已签名的 4.7.1 Apple Silicon 应用包。可直接把构建材料放在本地目录，不需要运行或登录该应用。

```sh
python3 channels/wechat/build.py --repo ../reference/channels/agent-wechat --media /Applications/AgentWechat.app
(cd backend && JAVA_HOME=$(/usr/libexec/java_home -v 21) ./mvnw package)
python3 channels/wechat/verify.py
(cd frontend && npm run build)
```

- [build.py](build.py) 从提交 `95a1232ed4e0a531cbe1a45596921816dfe2ba66` 导出干净的 Rust 工作区，应用 [补丁](linkmind.patch) 和 [依赖锁](Cargo.lock)，编译 wx。使用 `--check` 可单独复查补丁能否应用。首次构建需要获取锁定依赖，已有缓存可设 `CARGO_NET_OFFLINE=true`。
- 构建期核对 Apple 签名团队 `248S352SRV`、ffmpeg 和 ffprobe 摘要。保留上游 MIT、媒体来源、许可证与实际编译依赖清单。升级需同步复核 [WechatProcess](../../backend/src/main/java/com/linkmind/channel/wechat/WechatProcess.java) 中的提交、平台、锁文件和补丁摘要。发布签名及第三方再分发审查另行完成。
- 生成的 `dist/wechat` 和 Maven 产物不入 Git。后端资源路径为 `BOOT-INF/classes/wechat/`。[verify.py](verify.py) 核对最终 JAR 中的字节。未准备资源时干净构建仍可使用其他功能。开发环境重新制作组件后须重建后端。
- 运行时不需要参考仓库、旧 CLI、独立桌面应用、全局媒体程序或旧密钥。控制密钥只通过标准输入交给子进程，按账号签发的令牌只留在内存。浏览器没有通用微信 API 代理。数据目录为 `~/.linkmind/wechat/<连接 UUID>`，内含敏感登录资料，请勿分享。运行时目录仅用于提取校验后的程序。
- 「断开」保留资料，「退出微信」要核对退出回执，「移除连接」解绑并停用原授权。三者均不会删除历史凭证。切换账号使用新目录，旧账号的授权不自动沿用。

## 迁入旧连接

这是一次性本机管理操作。仅适用于已经绑定到 LinkMind、单账号、使用服务内置存储密钥的托管资料。外置 Profile、多个账号、未知资料格式、游标断层、未核对发送均停止迁入。保持旧应用和资料原件可恢复。

1. 停止新派发，先按操作 ID 核对待处理事项，备份升级前的 LinkMind 数据库。退出旧应用、服务、自动启动项和其他调用方。在新版 LinkMind 登录本地工作区以完成数据库升级，确认出现「迁入 LinkMind」，随后停止后端。既有接待开关和游标会保留。
2. 核对已登录的 LinkMind 用户 UUID 和旧服务数据目录。目录应含 `registry.sqlite`、`storage-key`、`owner.lock`、`accounts`。在断开外网的环境执行下列命令。需要本机 PostgreSQL 工具和访问 linkmind_demo 的权限，示例中的变量由管理员填写。不要指向个人微信应用目录。

```sh
python3 channels/wechat/migrate.py "$OWNER_UUID" "$OLD_SERVICE_DATA" --stopped
```

3. [准备程序](migrate.py) 对旧目录加排他锁，在私有备份目录保存原始文件、逐文件摘要和本机 linkmind_demo 的完整自定义格式转储。数据库转储包含其他工作区的私有内容，仅限本机数据库管理员保管。只在副本改写托管路径、撤销令牌和去除旧控制密钥。校验失败时不发布副本，不会自动覆盖已存在的目标。
4. 核对备份后启动 LinkMind，选择「迁入 LinkMind」。运行时会尝试锁住仍存在的原件。所有旧程序和自动启动项仍应保持关闭。原服务目录与独立应用包分开保留。连接、服务身份、账号或微信身份有差异时停止，不能用另一次扫码推断资料连续。确实需要从零开始时，选择「保留原件，改用新连接」。
5. 本人联网验收登录、双群、旧消息和附件、权限、事件位置及平台回执。切换后旧授权可能恢复收发，需提前确认。核验完成前不卸载。失败先停新版。无新增业务时恢复旧版、升级前的数据库快照和未改动的旧服务目录。有新增消息或派发时先保存两边增量，按原标识核对，避免恢复旧队列或覆盖其他业务。迁移程序不会自动回灌或删除资料。

## 离线复测

准备本机 linkmind_demo、JDK 21、前端依赖和 Chromium。用空白目录、模拟手机和虚构聊天资料运行，不启动真实账号。回放脚本仅删除本次随机创建的 schema。不要向测试配置传入真实账号或模型密钥。

```sh
python3 channels/wechat/test_migration.py
(cd backend && LINKMIND_CONCURRENCY_TESTS=1 JAVA_HOME=$(/usr/libexec/java_home -v 21) ./mvnw -o package)
python3 channels/wechat/verify.py
bash channels/wechat/replay.sh
bash channels/wechat/replay.sh --manual-only
bash channels/wechat/replay.sh --takeover
bash channels/wechat/replay.sh --inbox --browser
bash channels/wechat/replay.sh --channel
bash channels/wechat/replay.sh --owner --concurrency
bash channels/wechat/replay.sh --notices
```

`--takeover` 验证 1800 秒到期差值，重启同一测试后端，随后在随机 schema 中推进该条合成记录的期限，不修改系统时间。浏览器用例包含桌面和 390 像素窗口。原生测试只在随包资源存在时执行，数据库专项需要 `LINKMIND_CONCURRENCY_TESTS=1`。本人实机验收另见[验收清单](../../docs/channel/wechat-client.md#怎样验收)。
