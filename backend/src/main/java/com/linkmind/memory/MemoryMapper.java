package com.linkmind.memory;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.*;

/** Logical references are owner-checked by the calling transaction. */
@Mapper
interface MemoryMapper {
    @Select("""
        SELECT item_id,revision,statement FROM memory_current_background
        WHERE owner_id=#{owner}
        ORDER BY row_number() OVER (PARTITION BY prominence ORDER BY created_at DESC,item_id),
                 prominence DESC LIMIT 16
        """)
    List<PersonalContext.Fact> background(String owner);

    String page(String owner, UUID after, OffsetDateTime asOf, UUID topic, UUID entity, Integer offset);

    @Select("""
        SELECT EXISTS(SELECT FROM memory_supported_revision r JOIN memory_evidence e USING(item_id,revision)
            WHERE r.owner_id=#{owner} AND r.item_id=#{item} AND r.revision=#{revision}
              AND r.state='PUBLISHED' AND r.statement=#{statement} AND NOT e.confirmation
              AND e.source_id=#{source} AND e.source_version=#{version} AND e.quote=#{quote})
        """)
    boolean published(String owner,UUID item,int revision,String statement,UUID source,String version,String quote);

    List<UUID> directory(String owner, UUID cursor, String filter,int limit);
    // Carry forward only an exact, still current identity shown in the last private turn.
    @Select("""
        WITH previous AS (
            SELECT p.id FROM conversation_turn t
            JOIN conversation_available c ON c.id=t.conversation_id
            JOIN conversation_turn p ON p.conversation_id=t.conversation_id AND p.first_sequence<t.first_sequence
            WHERE t.id=#{turn} AND c.owner_id=#{owner} AND c.entry IN ('MAIN','CHAT') AND p.state='COMPLETED'
            ORDER BY p.first_sequence DESC LIMIT 1
        )
        SELECT DISTINCT l.profile::text FROM previous p JOIN conversation_tool_call t ON t.turn_id=p.id
        CROSS JOIN LATERAL jsonb_array_elements(t.receipt->'profiles') h
        JOIN memory_linked_profiles(#{owner}) l ON l.entity_id=(h->>'id')::uuid
        WHERE t.tool IN ('memory_search','memory_list','memory_get') AND t.state='SUCCEEDED'
          AND (l.profile->>'name'=#{name} OR EXISTS (SELECT FROM jsonb_array_elements(l.profile->'accounts') a
              WHERE #{name} IN (a->>'id',a->>'name')))
          AND conversation_memory_operation_current(t.operation_id) LIMIT 8
        """)
    List<String> previousProfiles(String owner,UUID turn,String name);

    List<String> linked(String owner,String name,String query,String refs);
    List<String> profiles(String owner, String items);
    List<String> memberships(String owner,String items);

    List<String> topicIndex(String owner, String items, UUID topic);

    @Select("""
        SELECT jsonb_build_object('itemId',i.id,'periods',p.periods)::text
        FROM jsonb_array_elements_text(CAST(#{items} AS jsonb)) hit
        JOIN memory_item i ON i.id=hit.value::uuid AND i.owner_id=#{owner} AND NOT i.forgotten
        CROSS JOIN LATERAL (
            SELECT jsonb_agg(jsonb_build_object('from',starts,'until',ends) ORDER BY starts) AS periods
            FROM (SELECT a.starts,a.ends,a.revision FROM memory_applicability a
                  WHERE a.item_id=i.id AND EXISTS (SELECT FROM memory_supported_revision s
                      WHERE s.item_id=a.item_id AND s.revision=a.revision)
                  ORDER BY abs(extract(epoch from a.starts-now())) LIMIT 8) bounds
            HAVING count(DISTINCT revision)>1
        ) p
        """)
    List<String> alternativePeriods(String owner,String items);

    @Select("SELECT item_id FROM memory_merge_target(#{owner},#{item},1)")
    UUID mergedItem(String owner, UUID item);

    @Insert("INSERT INTO memory_owner(owner_id) VALUES(#{owner}) ON CONFLICT DO NOTHING")
    void ensureOwner(String owner);

    @Select("SELECT version FROM memory_owner WHERE owner_id=#{owner} FOR UPDATE")
    long lockOwner(String owner);

    @Select("SELECT coalesce((SELECT version FROM memory_owner WHERE owner_id=#{owner}),0)")
    long version(String owner);

    @Update("UPDATE memory_owner SET version=version+1 WHERE owner_id=#{owner}")
    void changed(String owner);

    @Select("""
        SELECT c.entry FROM conversation_available c JOIN conversation_turn t ON t.conversation_id=c.id
        WHERE c.id=#{conversation} AND c.owner_id=#{owner} AND t.id=#{turn}
        """)
    String entry(String owner, UUID conversation, UUID turn);

    // Guarded turns never contribute inferred preferences. Only an exact, current Web statement
    // can support an explicit memory operation. Quotes, tool text and recovered edges cannot.
    @Select("""
        SELECT NOT EXISTS(SELECT FROM finance_guarded_turn g WHERE g.turn_id=#{turn})
          OR EXISTS(SELECT FROM conversation_web_input w JOIN conversation_message m ON m.id=w.message_id
             JOIN conversation_tool_call op ON op.turn_id=m.turn_id
             JOIN conversation_model_call mc ON mc.turn_id=op.turn_id AND mc.sequence=op.step
             JOIN conversation_available c ON c.owner_id=w.owner_id AND c.id=w.conversation_id
             LEFT JOIN assistant_preferences p ON p.owner_id=w.owner_id
             WHERE w.owner_id=#{owner} AND m.turn_id=#{turn} AND m.conversation_id=c.id AND m.role='user'
               AND w.assistant_generation=coalesce(p.generation,1) AND m.id::text=#{source}
               AND op.operation_id=#{operation} AND op.tool IN ('memory_save','memory_revise')
               AND op.state='PROPOSED' AND mc.accepted_at IS NOT NULL AND jsonb_exists(mc.message_ids,m.id::text)
               AND c.fixture_tools_allowed AND c.fixture_tools_version=op.access_version
               AND w.revision=encode(sha256(convert_to(m.text,'UTF8')),'hex')
               AND #{statement}=#{quote} AND m.text=#{quote})
        """)
    boolean mayRemember(String owner, UUID turn, UUID operation, String source, String statement, String quote);

    @Select("""
        SELECT w.id FROM delegated_work w JOIN conversation_available c ON c.id=w.main_id
        WHERE w.worker_id=#{conversation} AND w.state='ACTIVE' AND c.fixture_tools_version=w.grant_version
        """)
    UUID workerAudience(UUID conversation);

    @Select("""
        SELECT EXISTS (SELECT FROM memory_audience WHERE id=#{audience} AND owner_id=#{owner} AND active
            UNION ALL SELECT FROM memory_social_feed WHERE id=#{audience} AND owner_id=#{owner} AND active
            UNION ALL SELECT FROM delegated_work w JOIN conversation_available c ON c.id=w.main_id
            WHERE w.id=#{audience} AND c.owner_id=#{owner} AND c.fixture_tools_version=w.grant_version
              AND w.state IN ('ACTIVE','WAITING','PAUSED'))
        """)
    boolean audience(String owner, UUID audience);

    @Select("""
        SELECT jsonb_build_object('sourceId',s.source_id,'sourceVersion',s.source_version,'quote',r.quote,
               'occurredAt',s.occurred_at,'startOffset',r.start_offset,'endOffset',r.end_offset)::text
        FROM memory_reference_source s CROSS JOIN LATERAL memory_review_ranges(s.original) r
        WHERE s.owner_id=#{owner} AND s.turn_id=#{turn}
          AND memory_range_visible(s.owner_id,s.source_id,s.source_version,s.original,r.start_offset,r.end_offset)
        ORDER BY s.occurred_at,s.source_id,r.start_offset
        """)
    List<String> sources(String owner, UUID turn);

    // Bounded preceding owner turns under the same route. A successful image read
    // proves the action, not the content of the picture or the assistant's interpretation of it.
    @Select("""
        WITH previous AS (
            SELECT prior.id FROM conversation_turn t JOIN conversation_available c ON c.id=t.conversation_id
            CROSS JOIN LATERAL (
                SELECT id,provider,model,state FROM conversation_turn p WHERE p.conversation_id=t.conversation_id
                  AND p.first_sequence<t.first_sequence ORDER BY p.first_sequence DESC LIMIT 6
            ) prior
            WHERE t.id=#{turn} AND c.owner_id=#{owner} AND t.entry IN ('MAIN','CHAT')
              AND prior.provider=t.provider AND prior.model=t.model AND prior.state='COMPLETED'
              AND NOT EXISTS (SELECT FROM finance_guarded_turn g WHERE g.turn_id=prior.id)
              AND NOT EXISTS (SELECT FROM conversation_tool_call op WHERE op.turn_id=prior.id
                AND op.tool IN ('get_engineering_notes','memory_import') AND op.state='SUCCEEDED')
        )
        SELECT jsonb_strip_nulls(jsonb_build_object('sourceId',s.source_id,'sourceVersion',s.source_version,
            'quote',s.original,'occurredAt',s.occurred_at,'startOffset',0,'endOffset',length(s.original),
            'speakerRole','owner','observation',(
              SELECT jsonb_build_object('application',op.receipt->>'application','kind','avatar',
                  'viewer','assistant','accountHolder','assistant') FROM conversation_tool_call op
              WHERE op.turn_id=s.turn_id AND op.tool='read_channel' AND op.state='SUCCEEDED'
                AND op.receipt->>'kind'='AVATAR' AND op.receipt->>'subject'='SELF'
                AND op.receipt->'contentEvidence'->>'imagesProvided'='1'
              ORDER BY op.operation_id LIMIT 1)))::text
        FROM previous p JOIN memory_user_source s ON s.turn_id=p.id
        WHERE s.owner_id=#{owner} AND length(s.original)<=800
          AND memory_origin_passage_visible(s.owner_id,s.source_id,s.source_version,s.original)
        ORDER BY s.occurred_at DESC LIMIT 6
        """)
    List<String> previousEpisode(String owner,UUID turn);

    @Select("""
        SELECT jsonb_build_object('sourceId',m.id,'occurredAt',m.submitted_at)::text
        FROM conversation_message m JOIN conversation_available c ON c.id=m.conversation_id
        WHERE c.owner_id=#{owner} AND c.entry IN ('MAIN','CHAT') AND m.turn_id=#{turn} AND m.role='user'
          AND m.id IN (SELECT value::uuid FROM jsonb_array_elements_text(#{ids}::jsonb))
        ORDER BY m.sequence
        """)
    List<String> sourceTimes(String owner, UUID turn, String ids);

    @Select("""
        SELECT p.source_version FROM memory_resolve_reference(#{owner},#{source},#{quote}) p
        JOIN memory_reference_source s ON s.owner_id=#{owner} AND s.source_id=#{source} AND s.source_version=p.source_version
        WHERE (cast(#{turn} AS uuid) IS NULL OR s.turn_id=#{turn})
        """)
    String evidenceVersion(String owner, UUID turn, UUID source, String quote);

    @Select("SELECT start_offset FROM memory_resolve_reference(#{owner},#{source},#{quote}) WHERE source_version=#{version}")
    Integer referenceStart(String owner,UUID source,String version,String quote);

    @Select("SELECT 1 FROM memory_register_reference(#{owner},#{source},#{version},#{quote})")
    int registerReference(String owner,UUID source,String version,String quote);

    @Select("SELECT EXISTS(SELECT FROM memory_search_fragment WHERE owner_id=#{owner} AND source_id=#{source} AND source_version=#{version} AND quote=#{quote})")
    boolean wholeFragment(String owner,UUID source,String version,String quote);

    @Select("SELECT r.statement FROM memory_supported_revision r WHERE r.owner_id=#{owner} AND r.item_id=#{item} AND r.revision=#{revision} AND r.state='PUBLISHED'")
    String publishedStatement(String owner,UUID item,int revision);

    @Select("""
        SELECT quote FROM memory_search_fragment WHERE source_id=#{source} AND turn_id=#{turn} AND owner_id=#{owner}
        ORDER BY ordinal LIMIT 8
        """)
    List<String> sourceChoices(String owner, UUID turn, UUID source);

    @Select("SELECT memory_resource_purpose(#{owner},#{audience})")
    String resourcePurpose(String owner,UUID audience);

    @Select("""
        SELECT min(expires_at) FROM memory_grant WHERE owner_id=#{owner} AND audience_id=#{audience}
          AND purpose='draft' AND NOT revoked AND expires_at>now()
          AND item_id IN (SELECT value::uuid FROM jsonb_array_elements_text(#{items}::jsonb))
        """)
    OffsetDateTime draftExpiry(String owner,UUID audience,String items);

    @Select("""
        SELECT current_revision FROM memory_item WHERE id=#{item} AND owner_id=#{owner} AND NOT forgotten
        """)
    Integer current(String owner, UUID item);

    @Select("""
        SELECT EXISTS (SELECT FROM memory_supported_revision WHERE owner_id=#{owner} AND item_id=#{item}
          AND revision=#{revision} AND ((state='PUBLISHED' AND current_revision=revision)
            OR (state='PENDING' AND current_revision=base_revision)))
        """)
    boolean usableReceiptRevision(String owner, UUID item, int revision);

    @Select("""
        SELECT EXISTS (SELECT FROM memory_grant WHERE owner_id=#{owner} AND id=#{grant} AND NOT revoked AND (expires_at IS NULL OR expires_at>now())
          AND NOT EXISTS (SELECT FROM memory_source_exclusion f WHERE f.scope='PASSAGE' AND f.owner_id=#{owner}
                          AND f.source_id=memory_grant.source_id))
        """)
    boolean activeGrant(String owner, UUID grant);

    @Select("""
        SELECT jsonb_build_object('grantId',g.id,'itemId',g.item_id,'revision',g.revision,
            'audienceId',g.audience_id,'reader',coalesce(a.label,f.channel_key,w.title),
            'field',g.field_name,'continuous',g.continuous,'purpose',g.purpose,'expiresAt',g.expires_at)::text
        FROM memory_grant g JOIN memory_item i ON i.id=g.item_id AND i.owner_id=g.owner_id
        LEFT JOIN memory_audience a ON g.purpose='draft' AND a.id=g.audience_id AND a.owner_id=g.owner_id
        LEFT JOIN memory_social_feed f ON g.purpose='group_reply' AND f.id=g.audience_id AND f.owner_id=g.owner_id
        LEFT JOIN delegated_work w ON g.purpose='work' AND w.id=g.audience_id
        WHERE g.owner_id=#{owner} AND NOT g.revoked AND NOT i.forgotten AND (g.expires_at IS NULL OR g.expires_at>now())
          AND (CAST(#{item} AS uuid) IS NULL OR g.item_id=#{item})
          AND (CAST(#{audience} AS uuid) IS NULL OR g.audience_id=#{audience})
          AND (CAST(#{after} AS uuid) IS NULL OR g.id>#{after})
          AND EXISTS (SELECT FROM memory_fragment f WHERE f.owner_id=g.owner_id AND f.source_id=g.source_id
                      AND f.source_version=g.source_version)
          AND NOT EXISTS (SELECT FROM memory_source_exclusion f WHERE f.scope='PASSAGE' AND f.owner_id=g.owner_id AND f.source_id=g.source_id)
        ORDER BY g.id LIMIT 51
        """)
    List<String> grants(String owner, UUID item, UUID audience, UUID after);

    @Insert("""
        INSERT INTO memory_social_context_dependency(item_id,revision,context_item,context_revision,premise)
        SELECT #{item},#{revision},i.id,r.revision,true
        FROM jsonb_to_recordset(CAST(#{context} AS jsonb)) AS ref("itemId" uuid,revision integer)
        JOIN memory_item i ON i.id=ref."itemId" AND i.owner_id=#{owner}
        JOIN memory_revision r ON r.item_id=i.id AND r.revision=ref.revision
        WHERE i.id<>#{item}
        ON CONFLICT (item_id,revision,context_item,context_revision) DO UPDATE SET premise=true
        """)
    void recordRevisionOrigins(String owner,UUID item,int revision,String context);

    @Select("""
        SELECT memory_record_conversation_origins(#{owner},#{item},#{revision},
            coalesce((SELECT m.message_ids FROM conversation_model_call m
                JOIN conversation_turn t ON t.id=m.turn_id JOIN conversation c ON c.id=t.conversation_id
                WHERE m.turn_id=#{turn} AND m.purpose='INITIAL' AND c.owner_id=#{owner}
                ORDER BY m.sequence LIMIT 1),'[]'::jsonb),'[]'::jsonb)
        """)
    String recordAnalysisTurnOrigins(String owner,UUID turn,UUID item,int revision);

    @Insert("""
        INSERT INTO memory_context_passage(item_id,revision,source_id,source_version,quote,quote_hash,cited)
        SELECT #{item},#{revision},ref."sourceId",ref."sourceVersion",ref.quote,sha256(convert_to(ref.quote,'UTF8')),true
        FROM jsonb_to_recordset(CAST(#{passages} AS jsonb)) AS ref("sourceId" uuid,"sourceVersion" text,quote text)
        ON CONFLICT(item_id,revision,source_id,source_version,quote_hash) DO UPDATE
            SET cited=true
        """)
    void recordReviewPassages(UUID item,int revision,String passages);

    @Select("SELECT matter_id FROM memory_social_context WHERE owner_id=#{owner} AND source_id=#{source}")
    UUID sourceMatter(String owner,UUID source);

    @Select("SELECT matter_id FROM memory_item WHERE owner_id=#{owner} AND id=#{item}")
    UUID itemMatter(String owner,UUID item);

    @Select("SELECT memory_social_actor_can_update(#{event},#{item},#{revision})")
    boolean actorCanUpdate(UUID event, UUID item, int revision);

    @Update("UPDATE memory_item SET matter_id=#{matter} WHERE id=#{item} AND owner_id=#{owner} AND matter_id IS NULL")
    void socialItem(String owner,UUID item,UUID matter);

    @Insert("INSERT INTO memory_item(id, owner_id) VALUES(#{item},#{owner})")
    void create(String owner, UUID item);

    @Select("SELECT coalesce(max(revision),0)+1 FROM memory_revision WHERE item_id=#{item}")
    int nextRevision(UUID item);

    @Insert("""
        INSERT INTO memory_revision(item_id,revision,base_revision,state,statement,fields,valid_from,valid_until)
        VALUES(#{item},#{revision},#{base},#{state},#{statement},cast(#{fields} AS jsonb),#{from},#{until})
        """)
    void revision(UUID item, int revision, int base, String state, String statement, String fields, OffsetDateTime from, OffsetDateTime until);

    @Insert("""
        INSERT INTO memory_evidence(item_id,revision,source_id,source_version,quote)
        VALUES(#{item},#{revision},#{source},#{version},#{quote}) ON CONFLICT DO NOTHING
        """)
    int evidence(UUID item, int revision, UUID source, String version, String quote);

    @Update("""
        UPDATE memory_evidence SET subject_scope=#{scope},subject_mention=#{mention}
        WHERE item_id=#{item} AND revision=#{revision} AND source_id=#{source}
          AND source_version=#{version} AND quote=#{quote} AND NOT confirmation
        """)
    void attributeEvidence(UUID item,int revision,UUID source,String version,String quote,String scope,String mention);

    @Update("UPDATE memory_item SET current_revision=#{revision} WHERE id=#{item}")
    void setCurrent(UUID item,int revision);

    @Insert("""
        INSERT INTO memory_applicability(item_id,revision,starts,ends)
        SELECT item_id,revision,#{until},ends FROM memory_applicability
        WHERE item_id=#{item} AND starts<#{until} AND (ends IS NULL OR ends>#{until})
        """)
    void keepTail(UUID item,OffsetDateTime until);

    @Delete("""
        DELETE FROM memory_applicability WHERE item_id=#{item} AND starts>=#{from}
          AND (cast(#{until} AS timestamptz) IS NULL OR starts<#{until})
        """)
    void removeOverlaps(UUID item, OffsetDateTime from, OffsetDateTime until);

    @Update("""
        UPDATE memory_applicability SET ends=#{from} WHERE item_id=#{item} AND starts<#{from}
          AND (ends IS NULL OR ends>#{from})
        """)
    void truncateEarlier(UUID item,OffsetDateTime from);

    @Insert("INSERT INTO memory_applicability(item_id,revision,starts,ends) VALUES(#{item},#{revision},#{from},#{until})")
    void interval(UUID item,int revision,OffsetDateTime from,OffsetDateTime until);

    @Insert("""
        INSERT INTO memory_source_exclusion(owner_id,source_id,scope,operation_id,revoked_at)
        SELECT DISTINCT owner_id,source_id,'SOURCE',CAST(#{operation} AS uuid),now() FROM memory_fragment WHERE owner_id=#{owner} AND source_id=#{source}
        ON CONFLICT DO NOTHING
        """)
    int revokeSource(String owner,UUID source,UUID operation);

    @Select("SELECT fingerprint, result::text FROM memory_operation WHERE owner_id=#{owner} AND operation_id=#{operation} AND fingerprint IS NOT NULL")
    Receipt receipt(String owner,UUID operation);
    record Receipt(String fingerprint,String result) {}

    @Insert("""
        INSERT INTO memory_operation(owner_id,operation_id,fingerprint,result)
        VALUES(#{owner},#{operation},#{fingerprint},cast(#{result} AS jsonb))
        ON CONFLICT (owner_id,operation_id) DO UPDATE SET fingerprint=excluded.fingerprint,result=excluded.result
        WHERE memory_operation.fingerprint IS NULL
        """)
    void saveReceipt(String owner,UUID operation,String fingerprint,String result);

    @Update("UPDATE memory_item SET forgotten=true WHERE id=#{item} AND owner_id=#{owner}")
    void forgetItem(String owner,UUID item);

    @Insert("""
        INSERT INTO memory_source_exclusion(owner_id,source_id,scope,source_version,quote)
        SELECT #{owner},source_id,'PASSAGE',source_version,quote FROM memory_evidence WHERE item_id=#{item}
        UNION
        SELECT #{owner},source_id,'PASSAGE',source_version,quote FROM memory_context_passage WHERE item_id=#{item} AND cited
        ON CONFLICT DO NOTHING
        """)
    void forgetEvidence(String owner,UUID item);

    @Insert("""
        INSERT INTO memory_source_exclusion(owner_id,source_id,scope,source_version,quote)
        VALUES(#{owner},#{source},'PASSAGE',#{version},#{quote}) ON CONFLICT DO NOTHING
        """)
    void forgetFragment(String owner,UUID source,String version,String quote);

    @Insert("""
        INSERT INTO memory_source_exclusion(owner_id,source_id,scope,source_version,quote)
        SELECT owner_id,source_id,'PASSAGE',source_version,quote FROM memory_search_fragment WHERE owner_id=#{owner} AND turn_id=#{turn}
          AND source_id=(SELECT m.id FROM conversation_message m WHERE m.turn_id=#{turn} AND m.role='user'
                         AND m.model_step IS NOT NULL ORDER BY m.sequence DESC LIMIT 1) ON CONFLICT DO NOTHING
        """)
    void suppressForgetRequest(String owner,UUID turn);

    @Select("""
        SELECT EXISTS (SELECT FROM memory_supported_revision WHERE owner_id=#{owner} AND item_id=#{item}
          AND revision=#{revision} AND state='PUBLISHED' AND jsonb_exists(fields,#{field}))
        """)
    boolean hasField(String owner,UUID item,int revision,String field);

    @Insert("""
        INSERT INTO memory_grant(id,owner_id,item_id,audience_id,field_name,revision,continuous,source_id,source_version,purpose,expires_at)
        VALUES(#{id},#{owner},#{item},#{audience},#{field},#{revision},#{continuous},#{source},#{version},#{purpose},#{expiry})
        """)
    void grant(UUID id,String owner,UUID item,UUID audience,String field,int revision,boolean continuous,UUID source,String version,String purpose,OffsetDateTime expiry);

    @Update("UPDATE memory_grant SET revoked=true WHERE owner_id=#{owner} AND id=#{id} AND NOT revoked")
    int revoke(String owner,UUID id);

    @Select("""
        SELECT CASE WHEN CAST(#{audience} AS uuid) IS NOT NULL THEN EXISTS (
          SELECT FROM memory_grant WHERE owner_id=#{owner} AND audience_id=#{audience} AND purpose='work'
          AND NOT revoked AND (expires_at IS NULL OR expires_at>now()))
        ELSE EXISTS (SELECT FROM memory_item WHERE owner_id=#{owner} AND NOT forgotten)
          OR EXISTS (SELECT FROM memory_fragment WHERE owner_id=#{owner} AND turn_id IS DISTINCT FROM #{turn})
        END
        """)
    boolean hasSearchSources(String owner, UUID audience, UUID turn);

    @Select("""
        SELECT EXISTS (
          SELECT FROM memory_supported_revision r
          JOIN memory_applicability a ON a.item_id=r.item_id AND a.revision=r.revision
          WHERE r.owner_id=#{owner} AND r.state='PUBLISHED'
            AND a.starts<=now() AND (a.ends IS NULL OR a.ends>now()))
        """)
    boolean hasApplicablePrivateMemory(String owner);


    boolean userNamedSubject(String owner,UUID turn,String name);

    @Select("""
        SELECT EXISTS (SELECT FROM conversation_tool_call t JOIN conversation_turn ct ON ct.id=t.turn_id
          JOIN conversation_available c ON c.id=ct.conversation_id AND c.owner_id=#{owner}
          WHERE t.turn_id=#{turn} AND t.tool='memory_search' AND t.state='SUCCEEDED'
            AND t.receipt->>'searchedSubject'='owner')
        """)
    boolean searchedPersonalScope(String owner,UUID turn);


    List<String> revisions(String owner,UUID item,String terms,OffsetDateTime from,OffsetDateTime until,boolean includeRelated,String subject,String named);
    record Neighbor(String receipt,double similarity) {}
    List<Neighbor> semantic(String owner,String vector,OffsetDateTime from,OffsetDateTime until,String subject,String named);
    String latestUserInput(String owner,UUID turn);

    UUID characterAnchor(String owner,String characters,OffsetDateTime from,OffsetDateTime until,String subject,String named,String request);
    List<String> history(String owner,UUID source,String quote,String version,Integer fragment,Integer offset,
                         String terms,OffsetDateTime from,OffsetDateTime until,String subject,String named,OffsetDateTime applicableFrom,OffsetDateTime applicableUntil);
    List<String> shared(String owner,UUID audience,String purpose,UUID item,String terms,OffsetDateTime from,OffsetDateTime until);
}
