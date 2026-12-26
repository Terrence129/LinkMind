package com.linkmind.conversation.work;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class WorkTriggerTest {
    private static final ObjectMapper JSON=new ObjectMapper();
    private final WorkTools tools=new WorkTools(JSON);

    private ObjectNode selection() {
        var scope=JSON.createObjectNode().put("web",false).put("followUp",false).put("changesOnly",false)
                .putNull("until").putNull("quietStart").putNull("quietEnd");
        scope.putArray("threads");
        scope.putArray("reads");
        return scope;
    }

    @Test void unusedControlFieldsMustBeJsonNull() {
        for (var action:List.of("RUN","PAUSE","RESUME","PAUSE_TRIGGER","RESUME_TRIGGER","STOP","CANCEL")) {
            var args=JSON.createObjectNode().put("workId", UUID.randomUUID().toString()).put("version",2).put("action",action)
                    .putNull("zone").putNull("triggers").putNull("targetAt").putNull("moveTo");
            assertTrue(tools.valid(WorkTools.CHANGE_SCHEDULE,args));
            for (String key:List.of("zone","triggers","targetAt","moveTo")) {
                assertFalse(tools.valid(WorkTools.CHANGE_SCHEDULE,args.deepCopy().put(key,"null")));
                assertFalse(tools.valid(WorkTools.CHANGE_SCHEDULE,args.deepCopy().put(key,"")));
            }
        }
    }

    @Test void futureEventBindingsCannotAddTargetsOrChangeTheStaticReminderScope() {
        var args=JSON.createObjectNode().put("title","任务").put("goal","核验").put("zone","UTC").putNull("fixedText");
        args.putArray("triggers");
        var grant=selection();
        args.set("scope",grant);
        assertFalse(tools.valid(WorkTools.RECURRING,args));
        var thread=UUID.randomUUID().toString();
        grant.putArray("threads").add(thread);
        assertTrue(tools.valid(WorkTools.RECURRING,args));
        assertFalse(WorkTriggers.valid(grant.deepCopy().put("recipient","test")));
        assertFalse(tools.valid(WorkTools.RECURRING,args.deepCopy().put("fixedText","只做提醒")));
        grant.putArray("threads").add(thread).add(thread);
        assertFalse(WorkTriggers.valid(grant));
        args.remove("triggers");
        args.putArray("days").add(2);
        args.put("time","13:00").put("fixedText","固定正文");
        args.set("scope",selection().put("quietStart","22:30").put("quietEnd","06:00"));
        assertTrue(tools.valid(WorkTools.RECURRING,args));
        for (String key:List.of("web","followUp","changesOnly")) {
            args.set("scope",selection().put(key,true));
            assertFalse(tools.valid(WorkTools.RECURRING,args));
        }
        for (String invalid:List.of("25:00","23:01","9:00","null","")) {
            assertFalse(WorkTriggers.valid(selection().put("quietStart",invalid).put("quietEnd","23:01")));
        }
    }

    @Test void aPollIsExactlyOneStrictJsonObjectPerRequest() {
        for (String request:List.of("[]","1","{}{}","null","{\"key\":\"x\",\"key\":\"y\"}")) {
            var scope=selection();
            scope.putArray("reads").addObject().put("id","connector").put("arguments",request);
            assertFalse(WorkTriggers.valid(scope));
        }
        var scope=selection();
        scope.putArray("reads").addObject().put("id","connector").put("arguments","{\"key\":\"x\"}");
        assertTrue(WorkTriggers.valid(scope));
    }

    @Test void incompleteCoverageCannotBecomeAClaimAndEveryEvidenceEventIsUnique() {
        var args=JSON.createObjectNode().put("note","检查").put("condition","UNKNOWN").put("finish",false).putNull("text");
        args.putArray("basis");
        for (var coverage:List.of("FAILED","PARTIAL","NO_ACCESS")) {
            args.put("coverage",coverage);
            assertTrue(WorkCheck.valid(args));
            assertFalse(WorkCheck.valid(args.deepCopy().put("finish",true)));
            assertFalse(WorkCheck.valid(args.deepCopy().put("condition","MATCH")));
            assertFalse(WorkCheck.valid(args.deepCopy().put("condition","CLEAR")));
            assertFalse(WorkCheck.valid(args.deepCopy().put("text","全部已确认")));
        }
        args.put("condition","MATCH").put("coverage","COMPLETE").put("text","已确认");
        var basis=args.putArray("basis");
        var event=UUID.randomUUID().toString();
        basis.addObject().put("eventId",event).put("senderId","a");
        assertTrue(WorkCheck.valid(args));
        basis.addObject().put("eventId",event).put("senderId","b");
        assertFalse(WorkCheck.valid(args));
    }
}
