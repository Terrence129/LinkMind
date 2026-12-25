package com.linkmind.connector.execution;

import com.linkmind.connector.Connections.Target;
import com.linkmind.connector.ConnectorMapper.Account;
import com.linkmind.connector.protocol.ConnectorTransport.Tool;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import java.util.UUID;

import static com.linkmind.connector.execution.ConnectorActions.automatic;
import static org.junit.jupiter.api.Assertions.*;

class ConnectorRiskTest {
    private Target target(boolean read,boolean automatic,boolean destructive) {
        return target(read,automatic,destructive,null);
    }

    private Target target(boolean read,boolean automatic,boolean destructive,UUID key) {
        var schema=new ObjectMapper().createObjectNode().put("type","object");
        var account=new Account(UUID.randomUUID(),"user","service","work","https://example.org/mcp",
                key==null?"NONE":"API_KEY",null,null,"READY",1,"[]","[]","[]",null,false,key,key==null?null:"sample");
        return new Target(account,new Tool("operation","",schema,read,destructive),"id",automatic);
    }

    @Test void sharedCredentialsDoNotReplaceOrInvalidateADirectInstruction() {
        UUID key=UUID.randomUUID();
        var unmarked=target(false,false,false,key);
        assertTrue(automatic(unmarked,"LOW",()->true));
        assertFalse(automatic(unmarked,"LOW",()->false));
        assertFalse(automatic(unmarked,"REVIEW",()->true));
        assertFalse(automatic(unmarked,"",()->true));
        assertFalse(automatic(target(false,false,true,key),"LOW",()->true));
        assertFalse(automatic(target(true,true,true,key),"LOW",()->true));
        assertFalse(automatic(target(true,false,false,key),"LOW",()->true));
        assertTrue(automatic(target(true,true,false,key),"LOW",()->true));
    }

    @Test void directMcpReadStillHonorsCurrentReviewPolicy() {
        var direct=target(false,false,false,UUID.randomUUID());
        assertTrue(ConnectorActions.permitted(direct,"LOW",()->true,"LOW"));
        assertFalse(ConnectorActions.permitted(direct,"LOW",()->false,"LOW"));
        for (String mode:java.util.List.of("ASK","READ","UNKNOWN"))
            assertFalse(ConnectorActions.permitted(direct,"LOW",()->true,mode));
        assertFalse(ConnectorActions.permitted(target(true,false,false),"LOW",()->true,"LOW"));
        assertTrue(ConnectorActions.permitted(target(true,true,false),"LOW",()->true,"READ"));
    }

    @Test void lowRiskNeedsADirectOwnerInstructionForWrites() {
        var write=target(false,false,false);
        assertTrue(automatic(write,"LOW",()->true));
        assertFalse(automatic(write,"LOW",()->false));
        assertFalse(automatic(write,"REVIEW",()->true));
        assertFalse(automatic(write,"",()->true));
        assertFalse(automatic(target(false,false,true),"LOW",()->true));
    }

    @Test void neitherModelNorServiceCanOverrideReadRestrictions() {
        assertFalse(automatic(target(true,false,false),"LOW",()->true));
        assertFalse(automatic(target(true,true,true),"LOW",()->true));
        assertFalse(automatic(target(true,true,false),"REVIEW",()->true));
        assertTrue(automatic(target(true,true,false),"LOW",()->false));
    }
}
