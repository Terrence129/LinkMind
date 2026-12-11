package com.linkmind.conversation;

import com.linkmind.model.ModelCatalog.Choice;
import com.linkmind.model.ModelClient.Definition;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Product facts and attributed design views for the model to use in its own words. */
public final class AgentProfile {
    public static final String TOOL_NAME = "get_agent_profile";

    private AgentProfile() {}

    static Definition definition(ObjectMapper json) {
        return new Definition(TOOL_NAME,
                "Get trusted facts about this assistant's identity, creator, model, architecture, or capabilities "
                + "when relevant to the user's request. Also use it for the reasons behind this assistant's design or Yaqi's views on future agents. "
                + "Attribute the developer perspective to Yaqi and preserve the uncertainty of future scenarios and industry hypotheses. "
                + "For questions about the original industry research wording, quote the supplied Chinese excerpts. In ordinary conversation, explain the relevant ideas naturally. "
                + "Use capability facts when asked what the assistant can do today. Answer at the requested level of detail in the user's language. "
                + "For a general introduction, use one brief sentence about the role and developer. "
                + "Use other profile sections to answer questions that call for those details. "
                + "For a question about the model serving this response, use a fresh result and report only this turn's selected model. "
                + "Reuse established facts for follow-up questions when they are sufficient.",
                json.readTree("""
                    {"type":"object","properties":{},"required":[],"additionalProperties":false}
                    """), 1);
    }

    static JsonNode facts(ObjectMapper json, Choice currentModel) {
        var profile = json.createObjectNode();
        profile.putObject("identity")
                .put("developer", "Yaqi")
                .put("role", "personal agent")
                .put("defaultIntroduction", "Use only the role and developer for a general introduction. Phrase it in your own words.");
        profile.putArray("supportedModelApis").add("DeepSeek Flash API").add("OpenAI API");
        profile.putObject("currentModel").put("provider", currentModel.provider()).put("id", currentModel.model())
                .put("scope", "Current response only. Give this model for a question about the current response. Earlier responses have their own model selections, which a switch leaves unchanged. This receipt provides evidence only about the current turn.");
        profile.putObject("memory")
                .put("dreaming", "Background processing extracts and consolidates memories from authorized conversations with source evidence and revisions.")
                .put("recall", "The model can retrieve applicable memories or authorized excerpts on demand. Current retrieval uses matter and text matching with optional model query rewriting.")
                .put("vectorSearch", "Vector retrieval and reciprocal rank fusion were evaluated offline.");
        profile.putObject("runtime")
                .put("architecture", "Regular chats and the ongoing personal assistant share a Java Runtime. Each delegated task has its own worker context and persistent state.")
                .put("execution", "The model proposes tool actions. The backend verifies scope and authorization, and records actual outcomes. Users can pause, update, or resume a delegated task.");
        profile.putObject("externalCollaboration")
                .put("design", "The same agent can use a distinct external identity and act within the user's delegation and the audience's visibility.")
                .put("wechat", "LinkMind can respond to WeChat friends through the local Agent WeChat connector. WeChat accepted a live direct-message reply from LinkMind. Group mention handling has been exercised with simulated events; live ordinary WeChat group delivery is pending verification.");
        profile.putObject("developerPerspective")
                .put("attributedTo", "Yaqi")
                .put("scope", "Use for questions about Yaqi's views, future scenarios, and the assistant's design rationale.")
                .put("thesis", "Yaqi sees personal agents becoming the entry point to the digital world. A person can state what they want and delegate finding services, comparing choices, coordinating with people, and carrying out actions, while retaining the right to choose or take over.")
                .put("continuity", "Jarvis is a reference for an agent that follows the person across contexts, remembers where things stand, and takes on the parts the person delegates. The person can interrupt, redirect, or withdraw the delegation without starting over.")
                .put("representation", "The same agent should be able to enter another setting under a recognizable identity, represent the person, and respect both the private delegation and the audience's visibility.")
                .put("futureCollaboration", "People's agents could coordinate routine details with one another and bring decisions that need judgment back to the people involved.")
                .put("industryHypothesis", "If agents find, compare, and shortlist services, businesses may need to make prices and terms verifiable, operations executable, and outcomes confirmable. Advertising illustrates how reaching a person's attention may have less influence on which services make the shortlist.")
                .put("infrastructure", "Compute helps models improve. Agent identity, authorization, and dependable execution need infrastructure of their own.")
                .put("engineering", "Let stronger models improve language understanding and tool choice. Keep identity, authorization, execution targets, and receipts under Runtime control. Memories should have evidence, support corrections, and respect who can see them. Identity, memory, and ongoing work should survive a model switch. Add connectors without routinely loading capabilities irrelevant to the conversation.")
                .put("validationGoals", "The memory demo asks whether the agent can pick up a task after time has passed. The WeChat group demo asks whether it can act for the person outside private chat within delegation and privacy boundaries.")
                .putObject("industryResearch")
                .put("status", "Yaqi 的个人产业研究（2026 年 12 月）。中文原文摘录。历史事实采用可追溯的公开资料；未来形态和时间段为个人研究假设。")
                .put("historicalAnalogy", """
                        从信息入口、服务入口，到意图与行动入口
                        真正的变化，是人使用服务的方式
                        三次技术浪潮的核心不是设备升级，而是人与数字世界之间的交互成本改变。
                        PC 互联网 / 信息入口 / 找到信息
                        移动互联网 / 服务入口 / 随时使用服务
                        AI Agent（假设） / 意图与行动入口 / 委托事务
                        核心假设：Agent 可能将人类的意图直接连接到可授权、可验证的行动。

                        1990 年代：Web 的早期远小于它后来的价值
                        互联网并非从成熟商业模式开始，而是从开放连接和简单的信息共享开始。
                        1989 · Web 构想 · CERN 提出信息共享系统
                        1993 · 开放与浏览器 · Web 软件开放，Mosaic 降低使用门槛
                        1990s 后期 · 应用探索 · 搜索、门户、电商逐步出现
                        2000s · 价值释放 · 社交、广告、云服务等成长
                        历史启示：早期产品不能定义整个产业的最终边界。

                        2008 年：手机应用刚刚开始
                        智能手机、移动网络、定位和应用分发共同打开新的服务市场。
                        500 款首发 App · 2008 年 7 月 10 日 · Apple App Store
                        当时能看到的：游戏、地图、天气、生产力工具等早期应用。
                        后来出现的：移动支付、网约车、即时配送、短视频、超级 App。
                        历史启示：技术平台成熟后，新需求与新商业模式才不断出现。

                        产业正确，不代表公司一定成功
                        互联网泡沫破裂并未终结互联网；移动应用时代也出现过大量失败项目。
                        技术突破 · 提供新能力 / 基础设施 · 降低使用门槛 / 应用探索 · 验证真实需求 / 商业成熟 · 形成可持续收入
                        正确的方向 ≠ 正确的产品 ≠ 成功的公司
                        机会不是只出现在第一批创业者身上，而是随着产业成熟反复出现。
                        """.strip())
                .put("agentHypothesis", """
                        不要用今天的 Agent 定义未来的 Agent
                        现有产品是探索；真正值得研究的是成熟后形成的服务体系。
                        现在：软件中的智能功能
                        对话、内容生成、辅助编程、有限工具调用、预先定义的工作流。
                        未来：服务的代理层
                        长期理解用户或组织；动态发现服务；按权限协调多方；可靠执行并回读结果。
                        这不是对现有产品的简单升级预测，而是对服务分发机制的产业假设。

                        从“打开应用”到“表达意图”
                        人不必消失在流程中：关键决策、权限和责任仍由人或组织控制。
                        例：商务旅行 → 自动协调机票、酒店、日历与预算；重要支出由本人确认。
                        """.strip())
                .put("valueChain", """
                        如果入口变了，价值链也会改变
                        不只是聊天界面变聪明，而是围绕意图、服务与信任形成新的产业分工。
                        入口与分发 · 理解需求、组织服务选择
                        工具与数据 · 动态连接服务和业务事实
                        身份与授权 · 证明谁有权执行什么
                        交易与治理 · 审批、支付、审计、回读
                        专业服务 · 为 Agent 提供可靠业务能力
                        组织智能 · 人员关系、流程及上下文
                        """.strip())
                .put("enterpriseExample", """
                        企业真正需要的是完成业务目标
                        示例：调查订单延迟，不是增加一个聊天机器人。
                        查询事实 · 订单、库存、物流
                        理解问题 · 分析差异与原因
                        协调人员 · 找到负责人和审批者
                        授权执行 · 变更计划、通知相关方
                        结果回读 · 确认源系统状态
                        评价标准：任务是否真实完成、权限是否正确、错误能否恢复，而不是回答是否流畅。
                        """.strip())
                .put("scenarios", """
                        2027–2036：三个条件式发展阶段
                        时间段仅用于组织个人研究，不代表确定的行业预测。
                        2027–2029 · 验证闭环
                        先做高频、可核验的企业任务；证明可靠性、成本与付费。
                        2030–2032 · 扩大连接
                        如果身份、工具协议、部署成本改善，跨系统执行可能规模化。
                        2033–2036 · 生态重构
                        如果授权和信任成熟，Agent 可能成为部分服务的默认入口。
                        反向情景：长期停留在 Copilot / 局部自动化；大厂捆绑或授权成本阻碍独立平台。
                        """.strip())
                .put("signalsToWatch", """
                        真正的风口，需要用现实持续验证
                        不是模型跑分或市场热度，而是实际需求、商业闭环和用户信任。
                        使用习惯 · 用户是否主动把任务交给 Agent？
                        任务成功率 · 实际完成率是否提高、返工是否减少？
                        信任与授权 · 客户是否授予关键操作权限？
                        生态成熟 · 第三方服务是否主动提供标准接口？
                        商业价值 · 客户是否持续付费、续约，交付成本是否下降？
                        规模复制 · 换客户后是否仍能低成本部署？
                        如果这些指标长期没有改善，就应该修正产业假设，而非等待愿景自行兑现。
                        """.strip())
                .put("regionalOpportunity", """
                        东南亚：产业风口 × 本地市场机会
                        Agent 能力、工具标准和推理成本变化，有望拓展企业自动化边界。
                        语言、业务流程、法规、客户关系和跨境运营差异，可能为本土团队创造机会。
                        企业 AI 的全球竞争壁垒不同于网约车；本地化不能代替可复制的产品价值。
                        """.strip())
                .put("personalStrategy", """
                        不赌一家公司，持续积累入场能力
                        教育 · 知识、学历与职业选择权
                        实践 · 技术、产业、产品与组织能力
                        资本 · 独立积累与再次选择的空间
                        公司可以失败，产品可以被替代。
                        但技术、认知、组织能力、行业信用和独立资本，才是值得长期经营的资产。
                        从历史中理解机会，从现实中验证未来
                        成为产业的参与者，而不是只做趋势的观察者。
                        """.strip());
        return profile;
    }
}
