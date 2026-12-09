# Agent Runtime 核心源码调查

2026-12-08 · [LinkMind 当前设计](02-conversation-models.md)

**结论。** LinkMind 可以用一个小的 Java 轮次执行器承载未来功能。最值得移植的是三份实现各自处理一个难题的方式：FreeHand 用模型响应驱动循环，DeepSeek Harness 把一次模型调用看到的工具绑定到该次执行，OpenClaw 把停止生成、争夺终态、保存半段回复分开处理。三个仓库都提供了比类图更有价值的材料：能让错误实现失败的测试断言。

本报告静态阅读了 reference 下三个固定版本的代码及测试；下列链接固定到本机检出的提交。没有运行上游测试、做性能比较或调用真实模型。上游行为和 LinkMind 的实现建议在各节分别说明。

## 1. FreeHand：从用户输入到循环停止

用户提交一句话，submit 在会话锁内将用户消息加入历史，保存对话，再调用 run_turn。一次提交可以触发多次模型调用。运行层在每次调用前检查取消、轮数和已配置的成本上限；模型返回后，由提供方适配器 digest 提取新增内容、工具调用和回复。这样，决定是否需要工具的地方只有模型响应这一处。[提交入口](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/agent.py#L1642-L1664) · [循环入口](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/agent.py#L1676-L1714)

运行层逐项解析工具参数、执行、把结果按 call_id 加入上下文，再进入下一次模型调用。有文字和工具调用可以同时出现，已经输出文字并不触发轮次完成。没有调用且响应完整才走普通结束分支。空回复另有最多三次的处理，输出上限导致的不完整响应可继续。异常也有归属：普通工具异常变成模型可见的失败结果，取消异常继续向上传递。[响应和工具分支](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/src/freehand/runtime/agent.py#L1784-L1847)

**最值得读的测试。** 假模型预置三个响应：调用工具、给出最终回答、一个不应被请求的回复。测试数服务端实际收到的请求，断言恰好两次。另一个测试让工具执行中断，重建 Agent 后检查下一次发给模型的输入，原调用只对应一条“没有结果”的说明。前者能抓住多跑一轮，后者能抓住虚构成功。[三个相邻的端到端测试](https://github.com/microsoft/FreeHand/blob/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9/tests/test_runtime.py#L420-L468)

**给 LinkMind 的判断。** 保留这个循环及其停止条件的显式表达。适配器交出文本、调用、结束原因，核心决定是否还有工作。可移植假模型的请求计数和回填断言。FreeHand 自身的文件锁、Bash 工具、错误文本及重试次数属于它的运行环境。尤其是修复协议上缺失的工具结果，只能说明上次没有可靠回执，未来任何有外部效果的动作仍需自己的执行记录。

## 2. DeepSeek Harness：一轮、一小步、一次尝试各自记录什么

ReactLoopAgent 从 kick 进入 turn，在 preStep 捕获当步工具，进入 step 后消费模型流。每个分片都检查取消信号。中断时，有可保留内容就写带 interrupted 标记的 assistant/message；没有内容就记录 assistant/attempt。这让一次发出过的请求可以留下证据，同时避免页面出现空白的助手回答。[轮次与步骤入口](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/core/agent-loop/src/agent.ts#L271-L345) · [流式处理与中断记录](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/core/agent-loop/src/agent.ts#L463-L508)

正常结束时先保存助手消息，再根据结束原因和完整内容选择后续动作。达到输出上限时返回 max-tokens；没有工具调用时结束；有调用时把它们连同当步的 toolStep 和取消信号交给工具层。这里与 FreeHand 的策略有一个实质差异：同样是输出上限，两者一个可继续调用，一个显式返回结束原因。应由产品选定预算与用户体验，适配器必须保留这个差异所依赖的信息。[步骤结束与工具执行](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/core/agent-loop/src/agent.ts#L548-L587)

**最值得读的测试。** 模型看到名为 swap 的旧工具后，测试移除它，装入同名新实现，并新增 later。对旧步执行两个名称都得到 UNKNOWN_TOOL，新步才可以使用新定义。源码用定义对象的身份判等。它解决了“模型看到的契约和实际执行的代码是否一致”；用户授权仍是 LinkMind 需要独立检查的问题。[工具快照](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/core/tools/src/step.ts#L7-L45) · [替换同名工具的测试](https://github.com/deepseek-ai/deepseek-harness/blob/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/core/tools/tests/registry-composition.spec.ts#L330-L347)

**给 LinkMind 的判断。** 当步发出的工具声明就是本次提议的候选范围；执行时还须满足当前授权。在工具随应用发布、生产工具集合为空的阶段，用一次请求持有的只读定义集合即可。无需建设热更新或插件系统。保留轮次 ID、模型请求序号、工具调用 ID 的关系，就能解释用户按了一次发送，为何实际产生两次模型请求和一次工具执行。

## 3. OpenClaw：为什么取消需要独立于模型循环

abortChatRunById 利用 runId 找到当前运行实例，核对它仍有效，预留终态事件，并在取消监听器有机会清空缓冲之前截取部分回复。实际取消没有成立时，它恢复此前状态；取消已生效时，才确认终态，且检查同一位置是否已有替代运行实例。这个顺序保护了用户连续操作时的结果归属。[截取部分回复及核对实例](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/src/gateway/chat-abort.ts#L369-L435) · [取消提交与恢复](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/src/gateway/chat-abort.ts#L481-L520)

**最值得读的测试。** 让停止后的生产者收尾失败。测试同时检查保存操作报告警告、页面收到带原 runId 的错误事件、历史仍等于操作前的内容。看一次 abort 返回成功，覆盖不了“刷新后还能看到半段”这个体验。[部分回复保存失败的断言](https://github.com/openclaw/openclaw/blob/3882f42d261398e1fd45d8eb3f14b9480a7626d5/src/gateway/server-methods/chat-aborted-partial.test.ts#L115-L138)

**给 LinkMind 的判断。** 单后端进程可以用数据库条件更新裁定最终状态，省去 OpenClaw 的网关生命周期管理。仍要分别观测上游停止、历史持久化和页面显示。已确认的产品要求是保留用户看到的文字，服务端缓冲可能领先页面；应按最后已渲染序号截取。在写入失败的测试中，页面应能报告保存失败；后台也不能凭一次取消请求宣告历史已经保存。

## 4. 在 Spring Boot 里值得自己写多少

| 边界 | 首版建议 | 如何证伪 |
| --- | --- | --- |
| 轮次执行器 | 一个明确的循环负责检查预算与取消、调用模型、处理完整响应、回填结果。问用户也是普通文本出口。 | 同样的工具相关措辞，分别要求润色和实际查询。两种请求都允许由模型选择，实际工具调用数应能不同。 |
| 模型适配器 | 优先复用 Java 客户端已有的 HTTP、流解析和提供方协议支持。项目自有部分只负责映射必须保真的字段。具体 SDK 仍须用实际版本试验。 | 用文本与工具混合、参数截断、多个调用、缺失用量四类输入比较原始响应与适配结果。 |
| 对话与恢复 | PostgreSQL 保存轮次、用户可见历史、调用关联和终态。重连读取已有运行结果，执行者丢失时显式中断。 | 并发重复提交、停止与完成竞争、重启后读回；核对记录数、模型请求数和下一轮实际收到的文本。 |
| 工具边界 | 只校验本步已声明的能力、参数和有效授权，回填真实结果。本期只读工具放在测试配置中，记忆继续预留。 | 换同名定义、撤回权限、重复调用、执行后丢失回执，分别核对实际执行次数和标给模型的结果。 |

**当前设计最值得补测的两个窗口。** 第一，工具已经产生效果、进程却在写回执前退出。仅靠调用 ID 去重不能判断效果是否发生，未来有副作用的工具应能用操作 ID 核对，缺少证据时记录结果未知。第二，模型结束流已到服务端、最后一段文字尚未到浏览器，此时用户点击停止。验收要控制这两个时点，分别验证完成先提交和停止先提交的结果。

**复用结论。** 这次核查的核心代码使用 Python 和 TypeScript。对现有 Spring Boot 后端，直接可沿用的是提供方协议和测试输入、预期结果的设计；尚未验证可直接嵌入的 Java Runtime。建议先把一个普通回答、一个测试工具往返、一次停止后换模型续聊跑通，用同一组断言评估 Java 客户端，再决定哪些适配代码确实需要自己维护。
