# LinkMind 前端页面参考报告

2026-12-09（新加坡时间） · 调研建议

[产品决策](product-decisions.md#决策台账) · [Demo 验收](product-decisions.md#demo-必选场景与验收)

**优先看 FreeHand 的聊天布局，再看 Mem0 的记忆提示。** 前者适合普通多会话，后者能让用户在需要时查看本轮涉及的记忆。私人助手的独立入口与持续跟进体验参考 Dots。历史搜索、渠道状态与事项反馈各有独立的参考实现。

## 八个项目的取舍

| 优先级 | 项目 | 值得看的页面与交互 | 对 LinkMind 的建议 |
| --- | --- | --- | --- |
| 1 | FreeHand | 会话侧栏、搜索入口、对话与输入框。 [Web 页面](../../reference/FreeHand/src/freehand/web/index.html) | 把新建、搜索、切换和续聊保留在普通聊天工作区。 |
| 2 | Mem0 | `mem0-demo` 在回复附近提供可展开的记忆提示，区分读取、新增、更新和删除。 [记忆提示](../../reference/mem0/examples/mem0-demo/components/assistant-ui/memory-indicator.tsx) | 平时保持轻量，有真实记忆事件时允许展开查看具体条目。可以去掉示例中的相关性百分比。 |
| 3 | Hermes Agent | 历史会话页支持看来源、定位搜索命中并回到会话继续聊。 [SessionsPage](../../reference/hermes-agent/web/src/pages/SessionsPage.tsx) | 让用户从命中结果直接回到原对话，保留匹配消息前后的上下文。 |
| 4 | OpenClaw | 渠道详情把连接状态、故障信息与配对放在一起。 [渠道详情](../../reference/openclaw/ui/src/pages/channels/view.detail.tsx) · [配对](../../reference/openclaw/ui/src/pages/channels/view.pairing.tsx) | 用于渠道设置。让用户看见该渠道里的 Agent 身份、已授权范围和撤回入口。 |
| 5 | DSH Superagent Prototype | 执行面板展示活跃事项、运行状态与暂停操作。 [ExecutionStatus](../../reference/dsh-superagent-prototype/src/client/execution.tsx) | 借鉴列表上的状态呈现。事项页优先回答正在跟进什么、哪些需要我回复、哪些已经有结果。 |
| 补充 | deepseek-harness | 输入框附件和会话侧栏的交互可以从端到端测试追踪。 [附件上传](../../reference/deepseek-harness/apps/web/tests/file-upload-round.e2e.ts) · [侧栏拖拽滚动](../../reference/deepseek-harness/apps/web/tests/session-drag-scroll.e2e.ts) | 改到具体交互时再查实现与边界。 |
| 补充 | Letta Code | 终端里的会话选择器。 [ConversationSelector](../../reference/letta-code/src/cli/components/ConversationSelector.tsx) | 可参考会话切换交互。Web 页面布局优先查 FreeHand 和 Hermes。 |
| 低 | Claude Cookbooks | 面向开发者的实现示例。 [本地项目](../../reference/claude-cookbooks/) | 用于查实现思路，整页参考价值较低。 |

## 放到 LinkMind 的哪个位置

**私人助手和普通聊天各有入口。** Dots 在 ChatGPT 中拥有独立入口，换一个入口与同一个 Dot 交谈时可以延续记忆。LinkMind 可以让用户在私人助手里直接问「上次交给你的事怎么样了」，再从回复进入相应事项。普通聊天继续提供新建会话、历史搜索与续聊。 [Dots 使用说明](https://help.openai.com/en/articles/20001530-getting-started-with-your-dot) · [Dots 跨入口体验](https://learn.chatgpt.com/docs/dots) · [LinkMind 对话](../frontend/src/Chat.tsx) · [历史搜索](../frontend/src/HistorySearch.tsx)

**记忆详情放在实际发生记忆操作的回复旁。** 例如，用户问「上次约在哪里」，如果这一轮确实读取了相关记忆，就可以展开看读到了哪条。页面应从实际事件取状态，并按当前用户及会话的可见范围呈现。

**事项页承接持续跟进。** 用户从助手回复进入对应事项，能看到进展、需要本人决定的问题和实际结果。外部操作遇到失败或结果仍未知时，状态应如实呈现。 [LinkMind 事项页](../frontend/src/WorkItems.tsx)

**渠道设置说明身份和授权。** 如果渠道能力得到验证，用户应能看见助手以哪个身份出现、在哪个范围可代办，以及怎样撤回授权。撤回后，旧授权不能继续触发尚未发送的消息。普通微信群接入仍待验证，其他渠道的配对界面只能作为交互参考。 [Demo 验收](product-decisions.md#demo-必选场景与验收)

## 核验范围

本报告依据本机 `../reference` 中的页面源码、组件及测试文件，并以 Dots 官方文档核对产品体验。表格中的本地参考链接依赖相邻目录布局。各项目的实机视觉、移动端体验和源码复用许可尚未核验。若决定移植代码，先核对对应文件和依赖的许可，再验证 LinkMind 的正常入口和异常状态。

## 变更记录

- 2026-12-09 新增八个参考项目的页面盘点与 LinkMind 应用建议。
