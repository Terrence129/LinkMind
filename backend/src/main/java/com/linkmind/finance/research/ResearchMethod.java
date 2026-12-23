package com.linkmind.finance.research;

import java.util.List;
import java.util.Optional;

/** Small discovery surface. Only the selected resource is loaded into the exchange. */
public enum ResearchMethod {
    business("商业模式、竞争和治理"),
    cash("盈利质量、维持投入和股东现金"),
    valuation("估值路径、股本桥和反向检验"),
    industry("行业差异、失败情景与同业口径"),
    challenge("支持、反证与下一次验证"),
    review("按原版复盘、样本偏差与机会成本");

    private final String title;

    ResearchMethod(String title) { this.title = title; }

    public record Entry(String id, int version, String title) {}

    public Entry entry() { return new Entry(name(), 1, title); }

    public static List<Entry> catalog() {
        return java.util.Arrays.stream(values()).map(ResearchMethod::entry).toList();
    }

    public static Optional<ResearchMethod> find(String id) {
        return java.util.Arrays.stream(values()).filter(m -> m.name().equals(id)).findFirst();
    }
}
