package com.linkmind.connector;

import java.net.URI;
import java.util.*;

/** These providers require a field-limited requester. Keep the SQL recovery exclusion in sync. */
public final class FinancialEndpoints {
    private FinancialEndpoints() {}
    private static final Set<String> RESTRICTED = Set.of("fuyao.aicubes.cn","longbridge.com","longbridge.cn",
            "longportapp.com","sec.gov","hkma.gov.hk","hkexnews.hk","hkex.com.hk","tushare.pro","futunn.com");

    public static boolean restricted(String endpoint) {
        if (endpoint == null) return true;
        String host;
        try { host = URI.create(endpoint).getHost(); }
        catch (IllegalArgumentException malformed) { return true; }
        if (host == null) return true;
        var normalized = host.toLowerCase(Locale.ROOT).replaceFirst("[.]+$","");
        return RESTRICTED.stream().anyMatch(name -> normalized.equals(name) || normalized.endsWith("." + name));
    }
}
