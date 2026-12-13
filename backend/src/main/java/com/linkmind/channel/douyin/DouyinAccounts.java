package com.linkmind.channel.douyin;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Update;

import java.util.UUID;

@Mapper
interface DouyinAccounts {
    // Browsing the account grants no model access or delivery authority.
    @Insert("""
            INSERT INTO channel_connection(id,owner_id,account_id,own_username,application,label,
                enabled,selected,version,cursor,provider,model,can_initiate,receive_replies,record_memory,reply_search)
            VALUES (#{id},#{owner},#{account},#{identity},'douyin','抖音',false,true,1,0,'','',false,false,false,false)
            ON CONFLICT DO NOTHING
            """)
    int bind(UUID id, String owner, String account, String identity);

    @Update("""
            UPDATE conversation_notice SET state='CANCELLED',version=version+1
            WHERE connection_id=#{id} AND state IN ('REVIEW','QUESTION','RUNNING','READY')
            """)
    void cancelNotices(UUID id);

    @Update("""
            UPDATE channel_connection SET selected=false,enabled=false,version=version+1,unbound_at=now()
            WHERE owner_id=#{owner} AND id=#{id} AND application='douyin' AND selected AND version=#{version}
            """)
    int unbind(String owner, UUID id, long version);
}
