package com.linkmind.channel;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ChannelTextTest {
    @Test void timeoutDoesNotTreatAnUnknownApplicationResultAsSuccess() {
        var notice=OwnerFailure.describe("TURN_TIMEOUT", java.util.List.of(
                new ChannelMapper.ToolStatus(1,"connector_call","SUCCEEDED","UNKNOWN")));
        assertTrue(notice.contains("时间已用完"));
        assertTrue(notice.contains("待核对"));
        assertFalse(notice.contains("connector_call"));
    }

    private static String display(String value) {
        return ChannelText.PLAIN_TEXT.render(value,20000);
    }

    @Test void shortSectionsListsLinksAndCodeStayReadable() {
        String body = "## 最近两封\n\n- **会议** 周五\n- **样品** 已签收\n\n[查看详情](https://example.org/a_b)";
        assertEquals("最近两封\n\n• 会议 周五\n• 样品 已签收\n\n查看详情\nhttps://example.org/a_b",display(body));
        assertEquals(body,ChannelText.MARKDOWN.render(body,20000));
        assertEquals("1. 日程\n2. 订单\n   • 附件",display("1. 日程\n2. 订单\n   - 附件"));
        assertEquals("同一个群聊，两种生产关系。",display("**同一个群聊，两种生产关系。**"));
    }

    @Test void stacksTableFieldsUnderTheirLabels() {
        assertEquals("主题  会议\n时间  周五\n\n主题  订单\n时间  周一",
                display("|主题|时间|\n|---|---|\n|会议|周五|\n|订单|周一|"));
    }

    @Test void compactLayoutOnlyChangesGeneratedParagraphBreaks() {
        var compact=ChannelText.COMPACT_PLAIN_TEXT;
        String text="第一段。\r\n\r\n今天的**第二段**。";
        assertEquals("第一段。\n今天的第二段。",compact.render(text,2000));
        assertEquals("第一段。\n\n今天的第二段。",display(text));
        assertEquals("• 一\n• 二\n│ 三\n│ 四",compact.render("- 一\n\n- 二\n\n> 三\n>\n> 四",2000));
        assertEquals("列  甲\n列  乙",compact.render("|列|\n|---|\n|甲|\n|乙|",2000));
        assertEquals("示例\nx\n\n  y",compact.render("示例\n\n~~~\nx\n\n  y\n~~~",2000));
    }

    @Test void literalMaterialIsNotStrippedOrTruncated() {
        String literal = "a_b@example.org\n2 * 3 = 6\n@yaqi 😄\nhttps://example.org/a_b";
        assertEquals(literal,display(literal));
        assertEquals("a ** b\n  # preserve",display("~~~py\na ** b\n  # preserve\n~~~"));
        assertEquals("a ** b",display("\u0060a ** b\u0060"));
        String table = "一二三四五六七八九|时间\n---|---\na|b\nc|d\ne|f";
        assertEquals(table,ChannelText.PLAIN_TEXT.render(table,table.length()));
    }
}
