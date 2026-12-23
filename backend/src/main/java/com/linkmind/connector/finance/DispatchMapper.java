package com.linkmind.connector.finance;

import org.apache.ibatis.annotations.*;
import java.time.Instant;
import java.util.*;

@Mapper
public interface DispatchMapper {
    @Select("SELECT true FROM pg_advisory_xact_lock(hashtextextended(#{domain}, 9831))")
    boolean lock(String domain);

    @Select("""
            SELECT count(*) FILTER (WHERE dispatched_at>clock_timestamp()-interval '1 second') AS recent,
                   count(*) FILTER (WHERE finished_at IS NULL AND dispatched_at>clock_timestamp()-interval '40 seconds') AS active,
                   count(*) FILTER (WHERE dispatched_at>=#{midnight}) AS daily, max(retry_at) AS retry_at
            FROM finance_source_dispatch WHERE quota_domain=#{domain} AND status<>'cancelled_before_send'
              AND (dispatched_at>=least(#{midnight},clock_timestamp()-interval '40 seconds') OR retry_at>clock_timestamp())
            """)
    Usage usage(String domain, Instant midnight);

    record Usage(int recent, int active, int daily, Instant retryAt) {}

    @Insert("""
            INSERT INTO finance_source_dispatch(owner_id,operation_id,request_no,rights_ref,quota_domain,cost_micros,status)
            SELECT #{owner},#{operation},#{number},#{ref},#{domain},#{cost},'dispatched'
            FROM finance_current_rights WHERE owner_id=#{owner} AND id=#{ref}
            ON CONFLICT DO NOTHING
            """)
    int claim(String owner,UUID operation,int number,UUID ref,String domain,long cost);

    @Update("""
            UPDATE finance_source_dispatch SET status='cancelled_before_send',cost_micros=0,finished_at=clock_timestamp()
            WHERE owner_id=#{owner} AND operation_id=#{operation} AND request_no=#{number} AND finished_at IS NULL
            """)
    int cancelled(String owner,UUID operation,int number);

    @Update("""
            UPDATE finance_source_dispatch SET status=#{status},retry_at=#{retryAt},finished_at=clock_timestamp()
            WHERE owner_id=#{owner} AND operation_id=#{operation} AND request_no=#{number} AND finished_at IS NULL
            """)
    int finish(String owner,UUID operation,int number,String status,Instant retryAt);
}
