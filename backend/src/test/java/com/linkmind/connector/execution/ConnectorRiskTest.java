package com.linkmind.connector.execution;

import com.linkmind.connector.Connections.Target;
import com.linkmind.connector.protocol.ConnectorTransport.Tool;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static com.linkmind.connector.execution.ConnectorActions.automatic;
import static org.junit.jupiter.api.Assertions.*;

class ConnectorRiskTest {
    private Target target(boolean read,boolean automatic,boolean destructive) {
        var schema=new ObjectMapper().createObjectNode().put("type","object");
        return new Target(null,new Tool("operation","",schema,read,destructive),"id",automatic);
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
