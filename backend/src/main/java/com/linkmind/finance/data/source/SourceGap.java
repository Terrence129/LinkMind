package com.linkmind.finance.data.source;

import java.util.*;
import java.util.stream.Collectors;

/** Static owner-facing explanations. No supplier text, symbols or private records in a failed call. */
public enum SourceGap {
    NO_LOCAL_INSTRUMENT("本地资料未能核对该日期的证券身份。"),
    NO_FINANCIAL_DATA("当前来源未返回符合条件的金融数据。"),
    NO_FINANCIAL_EVIDENCE("请选择一份已有结果，或附上已确认的原件。"),
    EVIDENCE_AMBIGUOUS("同时选中了旧结果和新材料。请指定一份核对。"),
    FINANCE_LOCAL_ONLY("这次只查询了本地资料，没有匹配的数据。"),
    FINANCE_PRIVATE_INPUT("已绑定私密输入，仅在本地处理。请另行查询公开标的。"),
    FINANCE_PERMISSION("请在应用连接中核对数据用途授权，或使用有权处理的本地材料。"),
    FINANCE_COST("来源费用未知或需要付费，本次未派发。"),
    FINANCE_RETENTION("数据已超出允许的查看时间或不允许临时保留。"),
    FINANCE_RANGE("本次范围过大，请缩小期间或减少字段。"),
    FINANCE_NETWORK("来源网络不可用或已超时。"),
    FINANCE_QUOTA("当前额度不足、未知或需要等待。"),
    FINANCE_HISTORICAL("该来源无法证明指定时点的历史版本。");

    public static final Set<String> CODES=Arrays.stream(values()).map(Enum::name).collect(Collectors.toUnmodifiableSet());
    public final String message;
    SourceGap(String message) { this.message=message; }
}
