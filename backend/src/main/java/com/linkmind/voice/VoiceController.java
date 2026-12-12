package com.linkmind.voice;

import com.linkmind.channel.ChannelText;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.account.AccountAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.*;

import static com.linkmind.voice.SpeechCloud.invalid;

@RestController
@RequestMapping("/api/voice")
record VoiceController(VoiceService voices, VoiceMapper mapper, AccountAccess access,
                       TurnJournal journal) {

    private String web(HttpServletRequest request,UUID conversation) {
        String owner=access.requireWorkspace(request);
        journal.ownedConversation(owner,conversation,false);
        return owner;
    }

    @GetMapping
    VoiceService.Settings settings(HttpServletRequest request) {
        return voices.settings(access.requireWorkspace(request));
    }

    @PostMapping("/settings")
    VoiceService.Settings settings(HttpServletRequest request,@RequestBody VoiceService.Preference change) {
        String owner=access.requireWorkspace(request);
        voices.save(owner,change);
        return voices.settings(owner);
    }

    private Wave wave(MultipartFile file) throws IOException {
        if (file.isEmpty() || file.getSize()>Wave.MAX_BYTES) throw invalid("请选择 10 MB 以内的录音");
        try { return Wave.read(file.getBytes()); }
        catch (IllegalArgumentException e) { throw invalid("无法读取录音，请重新录制"); }
    }

    @PostMapping("/profiles")
    VoiceService.Settings create(HttpServletRequest request,@RequestParam String name,@RequestParam boolean consent,
                                 @RequestParam MultipartFile file) throws IOException {
        String owner=access.requireWorkspace(request);
        voices.create(owner,name,wave(file),consent);
        return voices.settings(owner);
    }

    @PostMapping("/profiles/{id}/refresh")
    VoiceService.Settings refresh(HttpServletRequest request,@PathVariable UUID id) {
        String owner=access.requireWorkspace(request);
        voices.refresh(owner,id.toString());
        return voices.settings(owner);
    }

    @DeleteMapping("/profiles/{id}")
    VoiceService.Settings remove(HttpServletRequest request,@PathVariable UUID id) {
        String owner=access.requireWorkspace(request);
        voices.delete(owner,id.toString());
        return voices.settings(owner);
    }

    record Preview(String voice,String text) {}
    @PostMapping("/preview")
    ResponseEntity<byte[]> preview(HttpServletRequest request,@RequestBody Preview input) {
        String owner=access.requireWorkspace(request);
        if (input.text()==null || input.text().length()>500) throw invalid("请将试听内容控制在 500 字内");
        return audio(voices.render(owner,input.voice(),input.text()).bytes());
    }

    record Transcript(UUID clip,String text) {}
    @PostMapping("/transcribe")
    Transcript transcribe(HttpServletRequest request,@RequestParam MultipartFile file,
                          @RequestParam(required=false) UUID conversation) throws IOException {
        String owner=conversation==null ? access.requireWorkspace(request) : web(request,conversation);
        byte[] data=wave(file).bytes();
        var text=voices.hear(owner,data);
        if (conversation==null) return new Transcript(null,text);
        var clip=UUID.randomUUID();
        mapper.store(clip,owner,conversation,null,text,data,null);
        return new Transcript(clip,text);
    }

    record Clips(List<UUID> messages,VoiceService.Choice choice) {}
    @GetMapping("/web/{conversation}")
    Clips clips(HttpServletRequest request,@PathVariable UUID conversation) {
        String owner=web(request,conversation);
        return new Clips(mapper.messages(owner,conversation),voices.choice(owner,"web",null));
    }

    @GetMapping("/web/{conversation}/{message}")
    ResponseEntity<byte[]> recording(HttpServletRequest request,@PathVariable UUID conversation,@PathVariable UUID message) {
        String owner=web(request,conversation);
        return audio(mapper.audio(owner,conversation,message).orElseThrow(TurnJournal::notFound).audio());
    }

    record Read(String revision,boolean reply) {}
    @PostMapping("/web/{conversation}/{message}")
    ResponseEntity<byte[]> read(HttpServletRequest request,@PathVariable UUID conversation,@PathVariable UUID message,
                                @RequestBody Read input) {
        String owner=web(request,conversation);
        var visible=mapper.reply(conversation,message).orElseThrow(TurnJournal::notFound);
        if (!com.linkmind.conversation.session.Session.digest(visible.body()).equals(input.revision())) throw changed();
        var choice=voices.choice(owner,"web",null);
        if (input.reply()) {
            if (!visible.web() || !voices.plan(owner,"web",null,visible.turn(),visible.spoken()).spoken()) throw changed();
            var cached=mapper.audio(owner,conversation,message);
            if (cached.isPresent()) return audio(cached.get().audio());
        }
        var data=voices.render(owner,choice.voice(),ChannelText.PLAIN_TEXT.render(visible.body(),20000)).bytes();
        web(request,conversation);
        if (!voices.current(owner,choice,"web",null) || !mapper.reply(conversation,message).filter(visible::equals).isPresent())
            throw changed();
        if (!input.reply()) return audio(data);
        mapper.store(UUID.randomUUID(),owner,conversation,message,visible.body(),data,choice.voice());
        return recording(request,conversation,message);
    }

    private static ResponseStatusException changed() {
        return new ResponseStatusException(HttpStatus.CONFLICT,"消息或声音设置已变更，请刷新后重试");
    }

    private static ResponseEntity<byte[]> audio(byte[] bytes) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.parseMediaType("audio/wav")).body(bytes);
    }
}
