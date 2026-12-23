package com.linkmind.finance.result;

import com.linkmind.Sha256;
import com.linkmind.channel.ChannelMapper;
import tools.jackson.databind.ObjectMapper;

import java.util.*;

/** An approved audience is tied to a provider, target, route generation and remote identity.
 * Only the audience kind and a digest appear in the reviewed source policy. */
public final class FinanceAudience {
    private FinanceAudience() {}

    public static Optional<String> destination(ChannelMapper channels,ObjectMapper json,String owner,UUID target,
                                               String provider) {
        if (target==null || provider==null || !Set.of("calculation","research").contains(provider)) return Optional.empty();
        var thread=channels.ownedThread(owner,target).filter(t->t.available()
                && Set.of("direct","group").contains(t.kind())).orElse(null);
        if (thread==null) return Optional.empty();
        return channels.connection(owner,thread.connectionId()).filter(ChannelMapper.Connection::enabled)
                .filter(c->channels.permissions(owner,c.id()).filter(p->p.canInitiate() && p.version()==c.version()).isPresent())
                .map(c->thread.kind()+":"+Sha256.hex(json.writeValueAsString(List.of(provider,target,c.id(),
                        c.version(),c.accountId(),thread.threadId(),thread.kind()))));
    }
}
