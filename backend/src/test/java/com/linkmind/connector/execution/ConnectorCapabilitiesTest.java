package com.linkmind.connector.execution;

import org.junit.jupiter.api.Test;

import static com.linkmind.connector.execution.ConnectorCapabilities.operationName;
import static org.junit.jupiter.api.Assertions.*;

class ConnectorCapabilitiesTest {
    @Test
    void modelNamesStayValidAcrossTheTruncationBoundary() {
        for (String tool : new String[]{"getJiraIssue","team.read-issue","a".repeat(18),"a".repeat(19),
                "searchJiraIssuesUsingJql",".".repeat(128)}) {
            String name=operationName("account:4:15",tool);
            assertTrue(name.matches("connector_op_[a-zA-Z0-9_-]{1,18}_[0-9a-f]{32}"),name);
            assertEquals(46+Math.min(18,tool.length()),name.length());
        }
        assertTrue(operationName("account:4:15","team.read-issue").startsWith("connector_op_team_read-issue_"));
    }

    @Test
    void bindingsRemainDistinctEvenWhenNamesShareTheSamePrefix() {
        String first=operationName("account:4:15","searchJiraIssuesUsingJql");
        assertEquals(first,operationName("account:4:15","searchJiraIssuesUsingJql"));
        assertNotEquals(first,operationName("account:4:16","searchJiraIssuesUsingText"));
        assertNotEquals(first,operationName("other:4:15","searchJiraIssuesUsingJql"));
    }
}
