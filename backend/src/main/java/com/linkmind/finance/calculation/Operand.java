package com.linkmind.finance.calculation;

import com.linkmind.finance.data.evidence.FactRef;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Currency;
import com.linkmind.finance.data.evidence.Fact;
import java.util.Objects;
import java.util.Set;

/** A role is unique within a calculation. Only the trusted resolver may assign user authorship. */
public record Operand(String role, FactRef factRef, String nodeId, Literal literal) {
    public Operand {
        if (!identifier(role) || (factRef == null ? 0 : 1) + (nodeId == null ? 0 : 1)
                + (literal == null ? 0 : 1) != 1 || nodeId != null && !identifier(nodeId))
            throw new IllegalArgumentException("operand");
    }

    public enum Author { user, assistant }

    public record Literal(Quantity quantity, Author author, String basis) {
        public Literal {
            Objects.requireNonNull(quantity);
            Objects.requireNonNull(author);
            requireText(basis);
        }
    }

    /** Scale is a positive multiplier (1000 for thousands), never a count of decimal places. */
    public record Quantity(String value, String unit, String currency, int scale, Period period,
                           String metric, String subject, String scope, String comparabilityId) {
        public Quantity {
            decimal(value);
            if (!identifier(unit) || scale <= 0 || period == null) throw new IllegalArgumentException("measure");
            if (currency != null) Currency.getInstance(currency);
            if (Set.of("money","price").contains(unit) != (currency != null))
                throw new IllegalArgumentException("currency");
            requireText(metric);
            requireText(subject);
            requireText(scope);
            requireText(comparabilityId);
        }

        public BigDecimal normalized() { return decimal(value).multiply(BigDecimal.valueOf(scale)); }
    }

    /** Both dates inclusive. Quarter is the fiscal ordinal. An instant has equal start and end dates. */
    public record Period(LocalDate start, LocalDate end, int fiscalYear, int quarter, String basis) {
        public Period {
            if (start == null || end == null || end.isBefore(start) || fiscalYear < 1 || fiscalYear > 9999
                    || quarter < 1 || quarter > 4 || basis == null
                    || !Set.of("instant","quarter","ytd","annual","ttm","forecast").contains(basis)
                    || basis.equals("instant") && !start.equals(end) || basis.equals("annual") && quarter != 4)
                throw new IllegalArgumentException("period");
        }
    }

    public static BigDecimal decimal(String value) {
        return Fact.decimal(value);
    }

    static boolean identifier(String s) {
        return s != null && s.matches("[a-zA-Z][a-zA-Z0-9._-]{0,79}");
    }

    private static void requireText(String s) {
        if (s == null || s.isBlank() || s.length() > 256) throw new IllegalArgumentException("context");
    }
}
