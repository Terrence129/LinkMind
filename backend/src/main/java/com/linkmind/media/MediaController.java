package com.linkmind.media;

import com.linkmind.account.AccountAccess;
import com.linkmind.conversation.turn.TurnJournal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import java.io.IOException;
import java.util.*;

@RestController
@RequestMapping("/api/conversations/{session}/media")
record MediaController(MediaMapper media, AccountAccess access, TurnJournal journal, MediaReader reader) {
    private String check(HttpServletRequest request,UUID session) {
        String owner=access.requireWorkspace(request);
        var conversation=journal.ownedConversation(owner,session,false);
        if (!Set.of("CHAT","MAIN").contains(conversation.entry())) throw TurnJournal.notFound();
        return owner;
    }

    @PostMapping
    MediaMapper.Info upload(HttpServletRequest request,@PathVariable UUID session,@RequestParam MultipartFile file) throws IOException {
        String owner=check(request,session);
        String name=Objects.requireNonNullElse(file.getOriginalFilename(),"").strip();
        String kind=name.substring(name.lastIndexOf('.')+1).toLowerCase(Locale.ROOT);
        if (file.isEmpty() || file.getSize()>25*1024*1024 || name.length()>180 || name.contains("/") || name.contains("\\")
                || name.chars().anyMatch(Character::isISOControl) || !MediaReader.TYPES.contains(kind))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"不支持的文件或超过 25 MB");
        if (!reader.worker().available()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"媒体处理环境未就绪");
        byte[] bytes=file.getBytes();
        String preview=null;
        try {
            var result=reader.read(owner,kind,bytes,0,true,false);
            if (MediaReader.IMAGES.contains(kind)) preview=result.images().getFirst();
        } catch (RuntimeException invalid) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,"文件无法解析或处理超时，请检查格式或重试");
        }
        UUID id=UUID.randomUUID();
        media.expire();
        media.save(id,session,name,kind,bytes,preview);
        return new MediaMapper.Info(id,null,null,name,kind,bytes.length,false);
    }

    @GetMapping
    List<MediaMapper.Info> list(HttpServletRequest request,@PathVariable UUID session) {
        check(request,session);
        return media.list(session);
    }

    @GetMapping("/{id}")
    ResponseEntity<byte[]> file(HttpServletRequest request,@PathVariable UUID session,@PathVariable UUID id,
                                @RequestParam(defaultValue="false") boolean preview) {
        check(request,session);
        var info=media.list(session).stream().filter(i->i.id().equals(id)).findFirst().orElseThrow(TurnJournal::notFound);
        var response=ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Content-Type-Options","nosniff");
        if (preview) {
            var image=media.preview(session,id).orElseThrow(TurnJournal::notFound);
            return response.contentType(MediaType.IMAGE_JPEG).body(Base64.getDecoder().decode(image.substring(image.indexOf(',')+1)));
        }
        return response.contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header("Content-Disposition",ContentDisposition.attachment().filename(info.name(),java.nio.charset.StandardCharsets.UTF_8).build().toString())
                .body(media.file(session,id).orElseThrow(TurnJournal::notFound).payload());
    }
}
