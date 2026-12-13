package com.linkmind.channel.wechat;

import org.apache.ibatis.annotations.*;
import java.util.UUID;

@Mapper
interface WechatStore {
    record Install(String owner, UUID directory,String account,String server,String state,String operation,UUID revision) {}

    @Select("SELECT owner_id,directory,account,server_id,state,operation,revision FROM wechat_installation")
    Install installed();

    @Insert("""
        INSERT INTO wechat_installation(owner_id,directory,account,server_id,state,revision)
        VALUES(#{owner},#{directory},#{account},#{server},#{state},#{revision}) ON CONFLICT DO NOTHING
        """)
    int create(Install install);

    @Update("""
        UPDATE wechat_installation SET server_id=#{server},state=#{state},operation=#{operation},revision=#{next}
        WHERE revision=#{previous} AND owner_id=#{owner}
        """)
    int change(String owner,UUID previous,UUID next,String server,String state,String operation);

    @Insert("""
        INSERT INTO channel_connection(id,owner_id,account_id,own_username,enabled,version,cursor,provider,model,application,label,selected,
                                      can_initiate,receive_replies,record_memory)
        SELECT directory,owner_id,account,#{username},false,1,0,'','','wechat','微信',true,false,false,false
        FROM wechat_installation WHERE revision=#{revision} ON CONFLICT DO NOTHING
        """)
    int bind(UUID revision,String username);

    @Update("""
        UPDATE channel_connection SET selected=false,enabled=false,version=version+1,unbound_at=now()
        WHERE owner_id=#{owner} AND application='wechat' AND selected
        """)
    void archive(String owner);

    @Delete("DELETE FROM wechat_installation WHERE owner_id=#{owner} AND revision=#{revision}")
    int remove(String owner, UUID revision);
}
