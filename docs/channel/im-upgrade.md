# 原生会话旧协作升级核查

[V180](../../backend/src/main/resources/db/migration/V180__im_legacy_recovery.sql) 同时适用于从旧版直接升级和已经执行 V179 的库。V177 开始，新任务的首事件带有真实成员代数，不参加旧任务修复。保留现有 Flyway 历史和所有原事件。

## 用户会看到什么

- 能证明一直在群的原参与人可以查看自己参与的旧记录。无关群成员依旧不可见。后来退出再加入的人不能查看上一次在群期间的协作。留在群里的另一方仍可查看自己可见的事件，不能单方续改。
- 升级误取消的委托通过核验后，曾经等待接受的委托仍需受邀方接受。已接受的协作回到「协作中」，需要重新提供方案或空闲时段，双方再确认。操作记录会依次显示原始事件、授权失效、升级后恢复待办。
- V179 曾清空待确认的方案正文、临时时段和确认标记。即使直接升级，Flyway 仍会执行 V179。恢复的待办使用原任务 ID、目标、范围和截止时间，开启新一轮协作，版本继续递增。旧方案的确认和时间不会自动沿用，不会补写日历。需要跟进的用户应重新选择 Work。
- 过期、撤权、联系关系重置或证据不足时，旧委托不再运行。双方仍需协作时，应核对当前成员和授权后重新发起。

## 如何判断

入群操作在同一事务内写入成员起点和对应的系统消息。离开及再次邀请会推进房间序号。V180 按双方各自的当前加入起点核对这条系统消息，要求它早于首次提交，并且从首个提交到当前版本的事件连续，首尾与任务匹配。迟到的改期、重新开启的协作和 V179 的撤销都不能作为首次提交。若缺少证据或时间相等，保留事件并隔离未经证实的一侧。核查依赖数据库记录的系统消息及事件时间顺序，发现过时钟回拨或历史导入改写时间的库应先在副本核实。

待办有更严格的条件。末次事件必须是 V179 写入的系统撤销，且内容摘要与该次迁移所写内容吻合。取消前应处于待办状态。双方账号均启用，两份授权开启于本次加入之后、原始提交之前，当前房间代数和两份授权版本均须吻合。双方没有拉黑，任一方向的联系状态自提交后未改动。仅修改备注不影响核验。群内双方可以没有好友关系。旧版没有完整的联系变更链，无法区分先拉黑再解除和其他联系状态变动，所以一律不自动续办。最后一次写入还会复查截止时间和原方案开始时间。

升级不会重新打开助手授权。涉及修复或隔离的任务会停止既有 Work 订阅。已完成记录保留原版本。恢复待办由现有触发器追加一条系统事件 `RECOVERED`，记录此次真实版本和授权范围，历史事件上原本缺少的证据保持为空。审计表 `im_legacy_review` 每个旧任务一行，只供升级核查，不参与运行时权限判断。

## 操作与核查

先在隔离副本演练，核对恢复数量和异常原因。正式升级前保留可恢复备份，暂停所有会写入 IM 的节点。迁移在同一事务内锁定相关表以避免并发变更，普通查询可继续，维护窗口应按副本演练耗时安排。按正常 Flyway 路径升级，不要跳过 V179、删除迁移记录或手动恢复成员资格。

升级前在 V176 至 V179 都可用下列只读查询估计受影响的任务数和人数。任务数和人数分别按 ID 去重。若已到 V177 或以上，给 WHERE 条件再加 `AND e.membership_epoch IS NULL` 排除有原生证据的新任务。这是候选范围，包含最终可能隔离的记录。

```sql
SELECT count(DISTINCT d.id) AS tasks, count(DISTINCT m.owner) AS people,
       count(DISTINCT d.id) FILTER (WHERE j.created_at < e.at) AS earlier_join
FROM im_delegation d
JOIN im_delegation_event e ON e.task_id=d.id AND e.version=1
JOIN im_member m ON m.room_id=d.room_id AND m.owner IN (d.initiator,d.peer)
LEFT JOIN im_message j ON j.room_id=m.room_id AND j.seq=m.first_seq AND j.kind='SYSTEM'
WHERE m.first_seq>1;
```

升级后、恢复服务前，按决策和双方证据分别统计。以下查询只输出计数和类别。

```sql
SELECT decision, initiator_proof, peer_proof, count(*) AS tasks
FROM im_legacy_review GROUP BY 1,2,3 ORDER BY 1,2,3;

SELECT count(DISTINCT x.owner) AS restored_people, count(DISTINCT q.task_id) AS restored_tasks
FROM im_legacy_review q JOIN im_delegation d ON d.id=q.task_id
CROSS JOIN LATERAL (VALUES (d.initiator,q.initiator_proof),(d.peer,q.peer_proof)) x(owner,proof)
WHERE x.proof='VERIFIED_JOIN';
```

| 决策 | 含义 |
| --- | --- |
| UNCHANGED | 双方原本就有合法视图 |
| HISTORY | 补回可证明的历史，保留任务状态及版本 |
| REVIEW_INVITATION | 恢复为等待接受 |
| RESUBMIT | 恢复为协作中，需重新提交方案或时段 |
| EXPIRED | 协作截止时间或方案开始时间已过，不续办 |
| AUTH_CHANGED | 房间、授权或联系状态已变化，或缺乏连续授权证据 |
| ISOLATED | 至少一侧的参与资格无法证明，只保留能确认的参与者视图 |

参与人证据中，`EXISTING` 表示已有可见资格，`VERIFIED_JOIN` 表示此次补回。隔离原因包括已离群 `LEFT_ROOM`、无法核对入群起点 `MISSING_JOIN`、当前加入不早于首次提交 `LATER_MEMBERSHIP` 和事件链不完整 `INCOMPLETE_LOG`。

下列异常计数应均为零。新业务继续推进后，活动任务的当前版本和成员可能已变化，核查应使用升级完成时的快照。

```sql
SELECT count(*) FILTER (WHERE recovered AND
            (q.version<>q.version_before+1 OR e.action IS DISTINCT FROM 'RECOVERED' OR e.actor IS NOT NULL
             OR cardinality(e.confirmed_by)<>0 OR e.artifact_digest IS NULL
             OR e.start_at IS NOT NULL OR e.end_at IS NOT NULL
             OR q.visible<>2 OR q.windows<>0)) AS invalid_recovery,
       count(*) FILTER (WHERE NOT recovered AND q.version<>q.version_before) AS altered_history,
       count(*) FILTER (WHERE decision='ISOLATED' AND q.visible=2) AS exposed_pair,
       count(*) FILTER (WHERE decision<>'UNCHANGED' AND q.subscriptions>0) AS old_work
FROM (
    SELECT r.*, d.version, r.decision IN ('REVIEW_INVITATION','RESUBMIT') AS recovered,
        (SELECT count(*) FROM im_task_access a WHERE a.task_id=r.task_id) AS visible,
        (SELECT count(*) FROM im_free_window f WHERE f.task_id=r.task_id) AS windows,
        (SELECT count(*) FROM im_work_subscription s
         WHERE s.task_id=r.task_id AND s.stopped_at IS NULL) AS subscriptions
    FROM im_legacy_review r JOIN im_delegation d ON d.id=r.task_id
) q LEFT JOIN im_delegation_event e ON e.task_id=q.task_id AND e.version=q.version_before+1;
```

[数据库回归](../../backend/src/test/java/com/linkmind/channel/im/agents/LegacyMembershipDatabaseTest.java)使用隔离 schema，覆盖 V176 直升、停在 V179 后升级、原成员退出重入、双方后加入、授权重置、拉黑再解禁、过期、备注变更和缺失入群凭据。升级前的事件按所有原字段逐条比对。
