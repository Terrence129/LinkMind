package com.linkmind.conversation.assistant;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.conversation.context.ConversationContext;
import com.linkmind.conversation.turn.Turn;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class AssistantProfileTest {
    private AssistantProfile value(String name, String avatar) {
        return new AssistantProfile(0L,name,avatar," 简短 "," 优先给出期限 ",false,false);
    }

    @Test void acceptsOnlyBoundedLocalThumbnailsAndStripsMetadata() throws Exception {
        var original = new BufferedImage(128,128,BufferedImage.TYPE_INT_RGB);
        var output = new ByteArrayOutputStream();
        ImageIO.write(original,"jpeg",output);
        String prefix = "data:image/jpeg;base64,";
        String jpeg = prefix + Base64.getEncoder().encodeToString(output.toByteArray());
        output.write(new byte[]{1,2,3});
        var saved = value("  桐 ",prefix + Base64.getEncoder().encodeToString(output.toByteArray())).checked(AssistantProfile.EMPTY);
        assertEquals(jpeg,saved.avatar());
        assertEquals("桐",saved.displayName());
        assertEquals("简短",saved.style());
        assertEquals("优先给出期限",saved.instructions());
        for (String ref : new String[]{"https://example.org/avatar",prefix + "bogus", prefix + "a".repeat(65536)})
            assertThrows(ResponseStatusException.class, () -> value("桐",ref).checked(AssistantProfile.EMPTY));
        assertThrows(ResponseStatusException.class, () -> value("桐".repeat(33),"").checked(AssistantProfile.EMPTY));
    }

    @Test void onlyPrivateMainRequestsReadTheOwnersSettings() {
        var db = (AssistantMapper) Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{AssistantMapper.class},
                (self,method,args) -> {
                    assertEquals("preferences",method.getName());
                    assertEquals("owner-a",args[0]);
                    return Optional.of(new AssistantContext.Preferences("桐","简洁","请使用中文"));
                });
        var provider = new AssistantContext(db,new ObjectMapper());
        var turn = new Turn(UUID.randomUUID(),UUID.randomUUID(),"owner-a",null,null,null);
        var main = new AgentTool.Scope(turn,"MAIN",1,false,true,false);
        var context = provider.instructions(main,Optional.empty());
        assertTrue(context.contains("请使用中文"));
        assertTrue(context.contains("\"assistantName\":\"桐\""));
        var worker = new ConversationContext.Assignment(UUID.randomUUID(),"task","goal");
        assertTrue(provider.instructions(main,Optional.of(worker)).isEmpty());
        // A denied request should not even have to fetch private settings.
        var denied = new AssistantContext(null, new ObjectMapper());
        for (String entry : new String[]{"CHAT","WORKER","EXTERNAL","MAIN"}) {
            var scope = new AgentTool.Scope(turn,entry,1,entry.equals("MAIN"),true,false);
            assertTrue(denied.instructions(scope,Optional.empty()).isEmpty());
        }
    }
}
