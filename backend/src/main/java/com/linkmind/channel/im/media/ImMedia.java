package com.linkmind.channel.im.media;

import com.linkmind.channel.im.ImMapper;
import com.linkmind.media.MediaFormat;
import com.linkmind.conversation.ConversationSchema;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.*;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class ImMedia {
    static final int PART = 1024 * 1024;
    private final AttachmentMapper mapper;
    private final ImMapper rooms;
    private final ConversationSchema schema;
    private final TransactionTemplate tx;

    public record Descriptor(String id, String name, String mime, long bytes, boolean thumbnail) {}

    ImMedia(AttachmentMapper mapper, ImMapper rooms, ConversationSchema schema, TransactionTemplate tx) {
        this.rooms = rooms;
        this.tx = tx;
        this.mapper = mapper;
        this.schema = schema;
    }

    @Scheduled(initialDelay = 600000, fixedDelay = 600000)
    void clean() {
        if (schema.isReady()) mapper.discardAbandoned();
    }

    /** Only a fresh, unpublished upload is bindable. Forward published files by visible message ID. */
    public Descriptor requireOwned(String owner, String id) {
        return require(mapper.owned(uuid(owner), uuid(id), null, null, true));
    }

    public Descriptor requireUpload(String owner, String id, String room, long epoch) {
        return require(mapper.owned(uuid(owner), uuid(id), uuid(room), epoch, false));
    }

    public Descriptor describe(String id) {
        return require(describeAll(List.of(id)).get(id));
    }

    /** Only for projecting previously authorised messages. Never resolve arbitrary client IDs here. */
    public Map<String, Descriptor> describeAll(List<String> ids) {
        if (ids.isEmpty()) return Map.of();
        return mapper.describe(ids.stream().distinct().map(ImMedia::uuid).toList()).stream()
                .collect(Collectors.toMap(Descriptor::id, Function.identity()));
    }

    static UUID uuid(String value) {
        if (value != null) {
            try {
                var id = UUID.fromString(value);
                if (id.toString().equals(value)) return id;
            } catch (IllegalArgumentException invalid) { /* Invalid or invisible. */ }
        }
        throw missing();
    }

    static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "附件已失效或不可见");
    }

    static Descriptor require(Descriptor value) {
        if (value == null) throw missing();
        return value;
    }

    /** Authorisation of the Agent's scope is checked by the caller, in addition to this message ACL. */
    public byte[] read(String owner, UUID message, String id) {
        UUID file = uuid(id);
        var info = require(mapper.attached(uuid(owner), message, file));
        if (info.bytes > 25L * PART) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "助手仅可读取 25 MB 以内的附件");
        var payload = new byte[(int) info.bytes];
        for (int offset = 0; offset < payload.length; offset += PART) {
            var data = mapper.part(file, offset / PART).data();
            System.arraycopy(data, 0, payload, offset, data.length);
        }
        require(mapper.attached(uuid(owner), message, file));
        return payload;
    }

    public Descriptor upload(String owner, UUID room, long epoch, MultipartFile file) throws IOException {
        try (var in = new BufferedInputStream(file.getInputStream())) {
            checkUpload(owner, room, epoch);
            return save(owner, room, epoch, file.getOriginalFilename(), file.getContentType(), file.getSize(), in);
        }
    }

    public Descriptor ingest(String owner, String name, byte[] payload) {
        try {
            return save(owner, null, null, name, "", payload.length, new ByteArrayInputStream(payload));
        } catch (IOException invalid) {
            throw new UncheckedIOException(invalid);
        }
    }

    private void checkUpload(String owner, UUID room, long epoch) {
        var member = rooms.access(owner, room.toString(), true);
        if (member == null) throw missing();
        if (member.epoch() != epoch || member.draftRequiresReview())
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先核对附件收件人");
    }

    private Descriptor save(String owner, UUID room, Long epoch, String name, String mime, long size, InputStream in) throws IOException {
        if (size < 1 || size > 100L * PART || name == null || name.isBlank() || name.length() > 200
                || name.contains("/") || name.contains("\\") || name.equals(".") || name.equals("..")
                || name.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择名称有效、非空且不超过 100 MB 的文件");
        }
        var id = UUID.randomUUID();
        in.mark(64);
        String type = MediaFormat.detect(in.readNBytes(64), name, mime);
        in.reset();
        // Do not hold a pooled DB connection during preview decoding.
        byte[] thumbnail = null;
        if (type.startsWith("image/") && size <= 25L * PART && !type.equals("image/webp")) {
            byte[] bytes = in.readNBytes((int) size);
            thumbnail = MediaFormat.thumbnail(bytes);
            in = new ByteArrayInputStream(bytes);
        }
        byte[] thumb = thumbnail;
        InputStream stream = in;
        tx.executeWithoutResult(status -> {
            mapper.save(id, uuid(owner), name, type, size, thumb, room, epoch, room == null);
            try {
                for (int offset = 0; offset < size; offset += PART) {
                    int length = (int) Math.min(PART, size - offset);
                    byte[] data = stream.readNBytes(length);
                    if (data.length != length) throw new EOFException("Incomplete upload");
                    mapper.append(id, offset / PART, data);
                }
                // Do not hold the room during decoding or chunk I/O. Fence the
                // upload at commit, then recheck this same scope at publication.
                if (room != null) {
                    if (rooms.lock(owner, room.toString()) == null) throw missing();
                    checkUpload(owner, room, epoch);
                }
            } catch (IOException invalid) {
                throw new UncheckedIOException(invalid);
            }
        });
        return new Descriptor(id.toString(), name, type, size, thumbnail != null);
    }
}
