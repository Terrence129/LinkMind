package com.linkmind.finance.data.source;

import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

public enum KnowledgeView {
    PUBLIC, PROVIDER, SYSTEM;
    @JsonValue public String wire() { return name().toLowerCase(Locale.ROOT); }
}
