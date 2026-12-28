package com.linkmind.channel;

import com.linkmind.model.ModelCatalog.Choice;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Connection controls for the selected local transport. History and sending are separate grants. */
public interface ChannelEndpoint {
    String application();
    String label();
    default String accountIdType() { return "ID"; }
    Reader reader();
    default ManualDelivery manualDelivery() { return null; }

    interface ManualDelivery {
        int limit();
        int fileLimit(ChannelMapper.Connection c);
        DeliveryReceipt sendFile(ChannelMapper.Connection c,UUID operation,String thread,com.linkmind.media.MediaMapper.Artifact file,
                                 java.util.function.BooleanSupplier current);
        String block();
        boolean available(ChannelMapper.Connection c,String thread);
        DeliveryReceipt sendText(ChannelMapper.Connection c,UUID operation,String thread,String text,
                                 java.util.function.BooleanSupplier current);
    }
    boolean configuredFor(String owner);
    String status(String owner);
    String refresh(String owner);
    default boolean currentQuestion(ChannelMapper.Connection source,ChannelMapper.Inbound event) { return false; }
    void enable(String owner, Choice choice, UUID connection, Long version);
    void disable(String owner, UUID connection, long version);

    /** Hide unsupported controls in the UI and enforce the same limits on direct API calls. */
    default boolean supports(ChannelMapper.Permissions grants, ChannelMapper.Access access) { return true; }
    default boolean supportsBatch() { return false; }

    /** Owner-facing reads only. Never mark read, admit an event or supply model context. */
    interface Reader {
        default Map<String,String> memberLabels(ChannelMapper.Connection account,String room) { return Map.of(); }
        /** Resolve a direct thread to a stable account. A missing mapping is never a person. */
        default java.util.function.Function<String,String> contactIds(ChannelMapper.Connection account) { return thread -> null; }
        default boolean listsGroupMembers() { return false; }
        Directory previews(ChannelMapper.Connection account, Set<String> threads);
        Page messages(ChannelMapper.Connection account, ChannelMapper.Thread thread, String cursor, String anchor);
        default Page history(ChannelMapper.Connection account, ChannelMapper.Thread thread, String cursor, String anchor) {
            return messages(account,thread,cursor,anchor);
        }
        default Content attachment(ChannelMapper.Connection account, ChannelMapper.Thread thread, String message,
                                   String revision, int index, boolean preview) { throw ChannelInbox.missing(); }
        Picture avatar(ChannelMapper.Connection account, String subject);
        Picture sticker(ChannelMapper.Connection account, ChannelMapper.Thread thread, String message);
    }

    record Picture(String contentType, byte[] bytes) {
        public static Picture read(String mime, java.io.InputStream stream, int limit) throws java.io.IOException {
            String type = mime == null ? "" : mime.split(";", 2)[0].strip();
            if (!Set.of("image/jpeg", "image/png", "image/webp", "image/gif").contains(type)) return null;
            byte[] bytes = stream.readNBytes(limit + 1);
            return bytes.length == 0 || bytes.length > limit ? null : new Picture(type, bytes);
        }
    }
    record Face(String name, String avatar) {}
    record Directory(Face account, Map<String, Preview> threads, Incoming incoming) {}
    record Incoming(Map<String, Set<String>> ids, boolean partial) {}
    record Preview(String text, String createdAt, String title, List<Face> members) {}
    record Quote(String serverId, String sender, String direction, String text) {}
    record Share(String id, String title, String author) {}
    // Public display metadata only. File handles, credentials and download URLs stay in the adapter.
    record Attachment(String type,String name) {
        public static boolean validName(String name) {
            return name!=null && !name.isBlank() && name.length()<=240 && !name.equals(".") && !name.equals("..")
                    && name.chars().noneMatch(ch->Character.isISOControl(ch) || Character.getType(ch)==Character.FORMAT
                            || ch=='/' || ch=='\\' || ch=='"');
        }
        public static Attachment of(String kind,String name) {
            String type=switch (kind) {
                case "image","jpeg","jpg","png","gif","webp" -> "image";
                case "video","mov","mp4","webm" -> "video";
                case "audio","ogg","mp3","wav","m4a","silk" -> "audio";
                case "pdf" -> "pdf";
                case "md","txt","csv" -> "text";
                default -> "file";
            };
            if (!validName(name)) name=switch (type) {
                case "image" -> "聊天图片";
                case "video" -> "视频";
                case "audio" -> "音频";
                default -> "附件";
            };
            return new Attachment(type,name);
        }
    }
    record Content(Attachment file,byte[] bytes) {}
    record Message(String id, String serverId, String sender, String avatar, String direction, String createdAt, String text,
                   Quote quote, boolean sticker, Set<String> actions, String revision, Share share, List<Attachment> media) {
        public Message(String id, String serverId, String sender, String avatar, String direction, String createdAt, String text,
                       Quote quote, boolean sticker, Set<String> actions, String revision, Share share) {
            this(id,serverId,sender,avatar,direction,createdAt,text,quote,sticker,actions,revision,share,List.of());
        }
        public Message(String id, String serverId, String sender, String avatar, String direction, String createdAt, String text,
                       Quote quote, boolean sticker, Set<String> actions, String revision) {
            this(id,serverId,sender,avatar,direction,createdAt,text,quote,sticker,actions,revision,null);
        }
    }
    record Page(List<Message> messages, String nextCursor, boolean partial, Message anchor, String source) {
        public Page(List<Message> messages, String nextCursor, boolean partial, Message anchor) {
            this(messages,nextCursor,partial,anchor,null);
        }
    }
}
