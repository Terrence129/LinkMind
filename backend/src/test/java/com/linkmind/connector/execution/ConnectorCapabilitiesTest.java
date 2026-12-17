package com.linkmind.connector.execution;

import org.junit.jupiter.api.Test;

import static com.linkmind.connector.execution.ConnectorCapabilities.operationName;
import static org.junit.jupiter.api.Assertions.*;

class ConnectorCapabilitiesTest {
    @Test
    void strictCallsDeclareAllFieldsIncludingRefresh() {
        var schema=ConnectorTools.CALL.parameters();
        assertTrue(ConnectorTools.CALL.strict());
        assertEquals("boolean",schema.at("/properties/fresh/type").asString());
        assertEquals(schema.path("properties").size(),schema.path("required").size());
    }

    @Test
    void modelNamesStayValidAcrossTheTruncationBoundary() {
        for (String tool : new String[]{"getJiraIssue","team.read-issue","a".repeat(34),"a".repeat(35),
                "searchJiraIssuesUsingJql",".".repeat(128)}) {
            String name=operationName("account:4:15",tool);
            assertTrue(name.matches("connector_op_[a-zA-Z0-9_-]{1,34}_[0-9a-f]{16}"),name);
            assertEquals(30+Math.min(34,tool.length()),name.length());
        }
        assertTrue(operationName("account:4:15","team.read-issue").startsWith("connector_op_team_read-issue_"));
    }

    @Test
    void bindingsRemainDistinctEvenWhenNamesShareTheSamePrefix() {
        String first=operationName("account:4:15","searchJiraIssuesUsingJql");
        assertTrue(first.contains("esUsingJql_"));
        assertTrue(operationName("account:4:16","searchJiraIssuesUsingText").contains("sUsingText_"));
        assertEquals(first,operationName("account:4:15","searchJiraIssuesUsingJql"));
        assertNotEquals(first,operationName("account:4:16","searchJiraIssuesUsingText"));
        assertNotEquals(first,operationName("other:4:15","searchJiraIssuesUsingJql"));
        assertNotEquals(first,operationName("account:5:15","searchJiraIssuesUsingJql"));
        assertTrue(first.contains("searchJiraIssuesUsingJql_"));
    }
}
