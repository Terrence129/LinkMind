package com.linkmind.conversation.turn;

import com.linkmind.conversation.session.Session;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/** Post-generation proof only. Never used to route a request or select a tool.
 * Reject extra words, extra claims, approximate results and ambiguous input. */
final class IndependentReply {
    private IndependentReply() {}

    static boolean verified(UUID turn,List<Session.Message> context,String reply) {
        var inputs=context.stream().filter(m->turn.equals(m.turnId()) && "user".equals(m.role())).toList();
        return inputs.size()==1 && reproducible(inputs.getFirst().text(),reply);
    }

    static boolean reproducible(String input,String reply) {
        if (input==null || reply==null || reply.isBlank() || input.length()>512) return false;
        if (input.equals(reply)) return true;
        // A reflow may change line breaks, but never omit, select or reorder words.
        if (reply.length()<=1024 && input.strip().replaceAll("\\s+"," ")
                .equals(reply.strip().replaceAll("\\s+"," "))) return true;
        String expression=input.strip();
        if (expression.endsWith("?") || expression.endsWith("？") || expression.endsWith("="))
            expression=expression.substring(0,expression.length()-1).strip();
        for (int i=1;i<expression.length()-1;i++) {
            char op=expression.charAt(i);
            if ("+-×*/÷".indexOf(op)<0) continue;
            String a=expression.substring(0,i).strip(), b=expression.substring(i+1).strip();
            if (!decimal(a) || !decimal(b)) return false;
            try {
                BigDecimal left=new BigDecimal(a), right=new BigDecimal(b);
                BigDecimal result=switch(op) {
                    case '+' -> left.add(right);
                    case '-' -> left.subtract(right);
                    case '*','×' -> left.multiply(right);
                    default -> left.divide(right);
                };
                return result.stripTrailingZeros().toPlainString().equals(reply);
            } catch (ArithmeticException | NumberFormatException failure) { return false; }
        }
        return false;
    }

    private static boolean decimal(String value) {
        return !value.isEmpty() && value.chars().allMatch(c->c=='.' || c>='0' && c<='9');
    }
}
