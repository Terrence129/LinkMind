# 长期记忆评测的依据和边界

2026-12-26 核对。LinkMind 用原创合成事件和问题，按[项目验收口径](acceptance.md#怎样证明行为和性能接近主流-agent)做版本间对照。未引入下列项目的代码、样本、截图、模型或评分服务。不同题库、授权范围、候选预算和评分器的分数不能直接排名。

| 作者资料 | 可以借鉴的实验设计 | 许可核对 |
| --- | --- | --- |
| [LongMemEval](https://github.com/xiaowu0162/LongMemEval) | 将事实更新、多会话、时间推理和证据不足分开。为同一问题标注依据的会话和原话，分别定位检索失败和回答失败。 | [仓库](https://github.com/xiaowu0162/LongMemEval/blob/main/LICENSE)和 [cleaned 数据卡](https://huggingface.co/datasets/xiaowu0162/longmemeval-cleaned)均标 MIT。 |
| [LongMemEval-V2](https://github.com/xiaowu0162/LongMemEval-V2) | [V2](https://arxiv.org/abs/2605.12493) 研究智能体从网页操作轨迹中学习。借鉴其查询隔离和质量、延迟双指标。题号、题型、正确答案和评分参数留在评测端。 | [仓库](https://github.com/xiaowu0162/LongMemEval-V2/blob/main/LICENSE)和[数据卡](https://huggingface.co/datasets/xiaowu0162/longmemeval-v2)均标 Apache-2.0。 |
| [LoCoMo](https://touchstoneai.org/locomo.html) | 用跨月、有日期的会话检验讲述人、事件次序和指代。按[对话轮次](https://github.com/snap-research/locomo#data)追溯依据，分清直接陈述和转述。 | [仓库](https://github.com/snap-research/locomo/blob/main/LICENSE.txt)采用 CC BY-NC 4.0，含署名与非商业限制。 |
| [MemoryAgentBench](https://arxiv.org/abs/2507.05257) | 分批加入信息，在同一历史上多次提问。检验纠正后过时事实能否退出，同时核对无关的独立依据是否保留。 | [仓库](https://github.com/HUST-AI-HYZ/MemoryAgentBench/blob/main/LICENSE)和[数据卡](https://huggingface.co/datasets/ai-hyz/MemoryAgentBench)标 MIT。[整合的上游数据](https://github.com/HUST-AI-HYZ/MemoryAgentBench)需逐项核对。 |
| [Mem0 memory-benchmarks](https://github.com/mem0ai/memory-benchmarks) | 分开记录写入、检索、回答与评分，保留逐题结果。固定模型、嵌入方式和候选数，按题型列分子、分母。 | [评测仓库](https://github.com/mem0ai/memory-benchmarks/blob/main/LICENSE)采用 Apache-2.0。另行下载的数据集各自适用原条款。 |

本地 `../reference/memory/` 已有 [Mem0 主库](https://github.com/mem0ai/mem0/tree/cae3d8cda89437863e047a311688d7f44cceef60) 和 [Graphiti](https://github.com/getzep/graphiti/tree/d34b01a4c3931ee320ced9ac72756075f970d3d1)，均为 Apache-2.0。上表最后一行核对的是独立评测仓库。本次无需克隆或运行外部项目。

## 如何独立复核

- **先冻结再比较。** 用开发集调试，按人物和场景留出盲测题。相同历史、读者、提问时点和候选预算下成对比较。看过错题并据此调参后，该题只能作回归样例，新一轮盲测另行留出。
- **按证据判分。** 先按到达时间截断，再按问题指向的时间选事实，最后按查询时仍有效的授权核对出处。多条证据缺一不可时，另记全命中率。无证据题单列，检索为空只能证明这次没有返回材料。
- **分开报告风险和模型表现。** 任一越权、泄露、已知错绑或撤回后复活都列明事件与受影响读者。若有自然回答，盲评人只看打乱顺序的匿名回答、问题和允许出示的证据。单列评审结论、模型实测及受控回放结果。
