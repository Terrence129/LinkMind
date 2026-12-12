package com.linkmind.channel.douyin;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

@Mapper
interface DouyinAccounts {
    // Browsing the account grants no model access or delivery authority.
    @Insert("""
            INSERT INTO channel_connection(owner_id,account_id,own_username,application,label,
                enabled,selected,version,cursor,provider,model,can_initiate,receive_replies,record_memory,reply_search)
            VALUES (#{owner},#{account},#{identity},'douyin','抖音',false,true,1,0,'','',false,false,false,false)
            ON CONFLICT DO NOTHING
            """)
    int bind(String owner, String account, String identity);
}
