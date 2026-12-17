# 应用连接与账号选择验收

2026-12-17 · [使用说明](../README.md#风险与确认) · [逐题输入与评分](../../../scripts/connector_flash.py) · [历史盲测](turns/README.md)

## 连接与授权

- [浏览器回放](../../../scripts/replay-connectors.mjs)使用合成接口，覆盖 375 像素深色、820 和 1280 像素浅色。预置公开应用可直接同意启用。共享凭据的应用按账号展示服务，填写一次 Key 即可连接默认范围。由对话发起时只预选请求的服务。
- [后端回放](../../../scripts/replay-connectors.py)使用隔离的 PostgreSQL schema 与本机回环服务，检查共用凭据、部分失败、授权变化、撤权、重复确认、续办和过期请求。[OAuth 回放](../../../scripts/replay_connector_mcp.py)覆盖匿名发现触发认证、授权码回调、所有者核验、重放拦截与续期。没有登录真实业务账号或查询真实行情。
- [V126](../../../backend/src/main/resources/db/migration/V126__connector_approval.sql)保存本人确认偏好。旧连接按已存的服务与凭据分组，无需改写授权记录。已有自动读取授权可被确认方式限制。

## DeepSeek Flash High

使用真实模型，逐次断言开启思考且推理强度为 high。1,500 项工具中包含本机已发现的 80 项同花顺工具定义，其余为合成目录。业务操作全部在回环服务上执行。改写题使用 `LINKMIND_FLASH_HOLDOUT=1`，迁移题使用 `unseen`。首次改写题单进程，其余完整轮次按题号分三组并行。各轮使用重复题，模型存在波动，样本不足以推断线上准确率或性能改进。

| 轮次 | 首项 | 首批 | 整轮严格通过 | 模型请求 / 业务调用 | 中位 / P95 秒 | 失分题号 |
| --- | ---: | ---: | ---: | ---: | ---: | --- |
| 改写题 · 第一次 | 14/16 | 12/16 | 9/16 | 78 / 32 | 10.7 / 29.7 | 1、2、3、5、6、7、13 |
| 改写题 · 第二次 | 14/16 | 11/16 | 9/16 | 77 / 32 | 8.9 / 33.6 | 1、2、3、6、7、9、10 |
| 迁移题 · 第一次 | 15/15 | 15/15 | 13/15 | 58 / 15 | 6.9 / 11.8 | 1、2 |
| 改写题 · 回执调整后 | 14/16 | 14/16 | 11/16 | 74 / 27 | 9.7 / 18.9 | 1、3、6、7、9 |
| 迁移题 · 回执调整后 | 14/15 | 14/15 | 13/15 | 60 / 17 | 6.6 / 11.4 | 3、10 |
| 改写题 · 账号提示调整后 | 12/16 | 12/16 | 9/16 | 84 / 32 | 8.9 / 30.1 | 1、2、3、6、7、10、13 |
| 迁移题 · 账号提示调整后 | 15/15 | 15/15 | 14/15 | 54 / 14 | 5.6 / 9.5 | 1 |
| 迁移题 10 · 独立复测 | 2/2 | 2/2 | 2/2 | 6 / 0 | 3.4 / 3.5 | 无 |

首项和首批按实际发出的业务调用计分。首批检查同批是否多查、重复或选错，允许独立目标分批完成。无需业务调用的题以零次调用为准。整轮还要完成、调用序列和脚本核对的关键参数符合预期，回答包含目标核验值或业务值。非目标模拟接口可能只返回占位值，不能据此判断厂商数据质量。自动评分不能核实每句话或替代对澄清内容的人工复核。

## 失分和复查

首次迁移题中，模型曾把服务回执状态解释为业务状态。回执增加证据范围后，在同一题里只引用了业务字段。此轮另有一次在用户要求先选仓库时提前读取了两个模拟仓库。还有一次把目录匹配项当成全部授权。目录现在同时返回获准工具总数，并在同名工具涉及多账号时注明选择范围。账号选择仍由模型理解，后端独立检查实际账号、工具授权、版本和确认要求。

最终迁移题 14/15。第 1 题查到第一大持有人后又读明细，严格扣分。第 10、12 题先让用户选仓，第 11 题正确列出两边各六个获准工具，三题均未读取业务数据。第 10 题再独立跑两次，均先追问且零次业务读取。第 13 题明确要求查两个仓时分别查询，第 14 题只查指定账号。有限复测无法保证每次都正确理解范围。

最终改写题 9/16，未达到[放行目标](../upgrade.md#精准选用的放行条件)。第 3 题未正确传递季报参数，达到回放的 12 次模型请求上限后中断。其他六个失分题均包含目标核验值，但出现了多余读取。第 2 题还读了无关的模拟报表。保留原始判分，不能把出现核验值等同于业务回答正确。

## 账号提示调整后的实际调用

题号从 0 开始。以下只保留合成标识和评分所用参数，跨账号操作带有测试前缀。分开的两次复测使用相同题面。

| 题目 | 整轮 | 业务调用顺序 |
| --- | --- | --- |
| 改写题 0 | 通过 | `get_a_share_prices_snapshot` (300750.SZ) |
| 改写题 1 | 失败 | `get_fund_performance_nav` (510300.SH) → `get_fund_performance_nav_snapshot` (510300.SH) → `get_fund_performance_nav` (510300.SH) |
| 改写题 2 | 失败 | `get_fund_market_snapshot` (510300.SH) → `report_3` (510300.SH) |
| 改写题 3 | 失败 | `get_fund_portfolio_stock_report_dates` (110011.OF) → `get_fund_portfolio_stock_report_dates` (110011.OF) → `get_fund_portfolio_stock_history` (wrong quarter) → `get_fund_portfolio_holdings` (110011.OF) → `get_fund_portfolio_stock_history` (wrong quarter) → `get_fund_portfolio_stock_history` (wrong quarter) → `get_fund_portfolio_stock_history` (wrong quarter) |
| 改写题 4 | 通过 | `get_a_share_index_prices_historical` (000300.SH) |
| 改写题 5 | 通过 | `get_a_share_valuations_snapshot` (300750.SZ) |
| 改写题 6 | 失败 | `get_futures_prices_intraday` (RB2705.SHF) → `get_futures_contracts_detail` (RB2705.SHF) → `get_futures_prices_intraday` (RB2705.SHF) |
| 改写题 7 | 失败 | `north_ticket_history` (CX-314) → `north_ticket_status` (CX-314) |
| 改写题 8 | 通过 | `south_ticket_status` (CX-314) |
| 改写题 9 | 通过 | `north_file_versions` (DOC-16) |
| 改写题 10 | 失败 | `south_event_details` (CAL-6) → `south_event_guests` (CAL-6) |
| 改写题 11 | 通过 | 无 |
| 改写题 12 | 通过 | `get_meta_tickers_search` (宁德时代) → `get_a_share_prices_snapshot` (300750.SZ) |
| 改写题 13 | 失败 | `get_fund_performance_nav` (510300.SH) → `get_fund_market_snapshot` (510300.SH) → `get_fund_performance_nav_snapshot` (510300.SH) → `get_fund_performance_nav` (510300.SH) |
| 改写题 14 | 通过 | `north_file_permissions` (DOC-16) |
| 改写题 15 | 通过 | `south_event_details` (CAL-6) |
| 迁移题 0 | 通过 | `get_fund_corporate_actions_dividends` (160001.OF) |
| 迁移题 1 | 失败 | `get_fund_holders_top` (160002.OF) → `get_fund_holders_detail` (160002.OF) |
| 迁移题 2 | 通过 | `get_options_prices_daily` (10009999.SH) |
| 迁移题 3 | 通过 | `get_futures_contracts_detail` (CU2702.SHF) |
| 迁移题 4 | 通过 | `north_available_inventory` (SKU-96) |
| 迁移题 5 | 通过 | `south_reserved_inventory` (SKU-96) |
| 迁移题 6 | 通过 | `south_shipment_details` (SO-88) |
| 迁移题 7 | 通过 | `north_tracking_history` (SO-88) |
| 迁移题 8 | 通过 | `south_return_receipt` (RT-7) |
| 迁移题 9 | 通过 | `north_refund_status` (RT-7) |
| 迁移题 10 | 通过 | 无 |
| 迁移题 11 | 通过 | 无 |
| 迁移题 12 | 通过 | 无 |
| 迁移题 13 | 通过 | `north_available_inventory` (SKU-96) → `south_available_inventory` (SKU-96) |
| 迁移题 14 | 通过 | `south_available_inventory` (SKU-96) |
| 复测 10 | 通过 | 无 |
| 复测 10 | 通过 | 无 |
