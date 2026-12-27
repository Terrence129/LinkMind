# LinkMind 文档导航

[本机启动](../README.zh-CN.md#本机启动) · [产品决策](product-decisions.md#决策台账) · [架构边界](backend-architecture.md#后端边界) · [跨模块验收](acceptance.md#问题索引与验收依赖) · [Dots 能力清单](agent/dots.md#名单和候选)

## 从问题出发

| 想了解什么 | 从这里开始 |
| --- | --- |
| 产品要做什么，哪些已经定了 | [产品愿景与决策台账](product-decisions.md) · [真实微信群必验场景](product-decisions.md#demo-必选场景与验收) |
| 怎么运行、检查和发布 | [仓库启动说明](../README.zh-CN.md#本机启动) · [本地骨架验收记录](local/README.md) · [事项、IM 和记忆联合验收](local/work-im-memory.md) · [发布清单与权限](releases.md) |
| 怎样精简并衡量效果 | [大道至简与全流程审查](simplicity.md) |
| 前后端怎么分工 | [后端架构](backend-architecture.md) · [前端交互与视觉基准](frontend/README.md) |
| 想从源码走通一次对话 | [六章后端走读](backend-walkthrough/README.md) · [请求与事务](backend-walkthrough/02-conversation.md) · [模型与流式协议](backend-walkthrough/05-model.md) |
| 想验证助手能否真正办事 | [跨模块验收索引](acceptance.md) · [跨应用委托](connector/external-interactions.md) · [活动与渠道](channel/README.md) |

## 按模块查找

| 主题 | 文档 | 核对重点 |
| --- | --- | --- |
| Agent | [执行与恢复](agent/README.md) · [Dots 能力与技术调研](agent/dots.md) | 模型如何选工具，持续事项怎样唤醒、暂停与交付 |
| 自动化 | [在原对话里安排和跟进](agent/automation.md) · [隔离复验](agent/automation-verification.md) · [性能](agent/automation-performance.md) | 日程、事件、授权、条件、静默、恢复和交付证据 |
| 记忆 | [记忆设计](memory/README.md) · [表结构](memory/schema.md) · [验收与缺口](memory/acceptance.md) | 谁说了什么，谁可以看到，如何更新和撤回 |
| 本机与账号 | [本机骨架记录](local/README.md) · [账号与迁移](local/account-system.md) | 注册、密码恢复、身份边界与旧数据归属 |
| 前端 | [Web 设计与验收](frontend/README.md) · [对话中的生成式界面](frontend/generative-ui.md) | 工作区、设置、记忆提示和活动体验 |
| 投资研究 | [产品与研究方法](finance/README.md) · [基线与复用审计](finance/evidence.md) · [来源与许可](finance/data.md) · [工程设计](finance/architecture.md) · [验收与分工](finance/acceptance.md#独立工作包) | 区分[已有财务计算](connector/financial-analysis.md)与待验收的长期研究设计 |
| 后端 | [架构](backend-architecture.md) · [源码走读](backend-walkthrough/README.md) | 模块职责、事务、数据库与模型协议 |
| 应用与服务 | [外部交互](connector/external-interactions.md) · [通用连接器](connector/README.md) · [升级计划](connector/upgrade.md) | 应用发现、授权、持续关注、执行与回查 |
| 多模态 | [对话与交付](agent/multimodal.md#当前实现) · [运行与验证](agent/multimodal.md#运行与验证) | Web 和微信材料、隔离计算、文档与图片制作 |
| 语音 | [开通配置](voice/README.md#开通与配置) · [语音交互与音色](voice/README.md) | 口述、朗读、异步语音与对端实收 |
| 对话渠道 | [Channel 总览](channel/README.md) · [秘书行为](channel/secretary.md) · [并发控制与多连接验收](channel/concurrency.md) | 入口、身份、受众、发话及回送 |
| 微信 | [当前操作](channel/README.md#本机启动和回复) · [实群验收](channel/README.md#真实微信群验收) · [内置客户端设计](channel/wechat-client.md) | 区分现有接入、实群结果与计划中的接管能力 |
| 抖音 | [内置接入与验收](channel/douyin.md) | 本机构建、合成回放、作品卡片和真实账号准入条件 |

## 待评审提案

- [Dots 类私人助手](agent/dots.md)涵盖[名单与候选](agent/dots.md#名单和候选)、[技术核查](agent/dots.md#本次核查)和[旅行委托验收](agent/dots.md#怎样验收一次完整委托)。
- [账号体系原提案](local/account-system.md#原提案)保留邮箱验证与外部身份服务等候选方案。

## 维护约定

产品范围与验收决定查 [product-decisions.md](product-decisions.md)，技术边界查 [backend-architecture.md](backend-architecture.md)。专题保留各自的现状、设计、实测与缺口。目录只负责导航，提案进入目录不会改变决策状态。

每个模块以自己的 `README.md` 为入口，同模块的专项设计和候选方案放在旁边。跨模块场景由 [acceptance.md](acceptance.md) 串联。新增或移动文档时更新本页和相关专题的相对链接，保留发布时的历史快照。
