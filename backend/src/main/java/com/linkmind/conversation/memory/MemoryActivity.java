package com.linkmind.conversation.memory;

import com.linkmind.conversation.session.ConversationHistory.MemoryCitation;
import com.linkmind.conversation.turn.Turn.ToolProgress;
import com.linkmind.conversation.work.WorkTools;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/** A browser projection of one committed tool operation, separate from its model receipt. */
public record MemoryActivity(ConversationMemoryMapper mapper, ObjectMapper json) {
    public enum Kind { READ, ADD, UPDATE, FORGET }
    public record Summary(Kind kind, int count) {}
    public record Entry(String id, UUID operationId, Kind kind, String text, List<MemoryCitation> sources) {}
    public record Write(UUID operationId, Kind kind, UUID itemId, Integer revision, String text) {}

    private record Read(UUID item, Integer revision, UUID source, String sourceVersion, String text, String quote) {}
    private record ReadKey(UUID item, Integer revision, UUID source, String sourceVersion, String quote) {}

    private static final Set<String> WRITES = Set.of("memory_save", "memory_revise", "memory_confirm", "memory_support", "memory_forget");
    private static final Set<String> SAFE_RECEIPT_FIELDS = Set.of("status", "itemId", "revision", "sourceId",
            "sourceVersion", "originalOperationId", "importId", "evidenceAdded");

    public Map<UUID, Write> writes(List<ToolProgress> tools, boolean includeText) {
        var ids = tools.stream().filter(tool -> WRITES.contains(tool.tool()) && succeeded(tool))
                .map(ToolProgress::operationId).distinct().toList();
        if (ids.isEmpty()) return Map.of();
        return mapper.memoryActivityWrites(json.writeValueAsString(ids), includeText).stream()
                .collect(Collectors.toMap(Write::operationId, Function.identity()));
    }

    public boolean evidenceRead(ToolProgress tool) {
        return MemoryTools.EVIDENCE_READS.contains(tool.tool());
    }

    public JsonNode publicReceipt(ToolProgress tool) {
        JsonNode receipt = tool.receipt();
        if (receipt == null || receipt.isNull()) return null;
        if (com.linkmind.channel.archive.ArchiveTools.NAME.equals(tool.tool())) return null;
        if (WorkTools.READ.equals(tool.tool()) && receipt.path("receipts").isArray()) {
            var result = (ObjectNode) receipt.deepCopy();
            for (JsonNode node : result.path("receipts")) {
                if (!(node instanceof ObjectNode nested)) continue;
                var child = json.treeToValue(nested, ToolProgress.class);
                nested.set("receipt", publicReceipt(child));
            }
            return result;
        }
        if (!evidenceRead(tool) && !WRITES.contains(tool.tool()) && !receipt.has("eligiblePassages")) return receipt;
        var result = json.createObjectNode();
        for (String field : SAFE_RECEIPT_FIELDS) {
            if (receipt.path(field).isValueNode() && !receipt.path(field).isNull()) result.set(field, receipt.path(field));
        }
        return result;
    }

    public Summary summary(ToolProgress tool, Write write) {
        if (write != null && succeeded(tool)) return new Summary(write.kind(), 1);
        int count = reads(tool).size() + profiles(tool).size();
        return count == 0 ? null : new Summary(Kind.READ, count);
    }

    private List<String> profiles(ToolProgress tool) {
        if (!evidenceRead(tool) || !succeeded(tool)) return List.of();
        var names=new ArrayList<String>();
        for (var profile:tool.receipt().path("profiles")) {
            if (!profile.hasNonNull("basis")) continue;
            var accounts=new ArrayList<String>();
            for (var a:profile.path("accounts")) accounts.add(a.path("application").asString()+" · "+a.path("id").asString());
            names.add(profile.path("name").asString()+"　"+String.join("、",accounts));
        }
        return names;
    }

    public List<Entry> details(String owner, UUID conversation, ToolProgress tool, boolean readAvailable, Write write) {
        UUID operation = tool.operationId();
        if (write != null && succeeded(tool)) {
            if (write.kind() == Kind.FORGET) {
                return List.of(new Entry(operation.toString(), operation, Kind.FORGET, "已按请求忘记指定内容。", List.of()));
            }
            var citations = mapper.memoryActivityWriteCitations(owner, write.itemId(), write.revision());
            if (citations.isEmpty() || write.text() == null) return List.of();
            return List.of(new Entry(operation.toString(), operation, write.kind(), write.text(), citations));
        }
        if (!readAvailable) return List.of();
        var details = new ArrayList<Entry>();
        for (String profile:profiles(tool))
            details.add(new Entry(operation+":profile:"+details.size(),operation,Kind.READ,profile,List.of()));
        var reads = reads(tool);
        for (int index = 0; index < reads.size(); index++) {
            Read read = reads.get(index);
            var source = mapper.locateCitation(owner, read.source(), read.quote(), read.revision(), false);
            if (source == null || read.sourceVersion() != null && !read.sourceVersion().equals(source.sourceVersion())) continue;
            var citations = new LinkedHashSet<MemoryCitation>();
            citations.add(source);
            if (read.item() != null && read.revision() != null) {
                mapper.reviewCitations(conversation, read.item(), read.revision(), false).stream()
                        .map(c -> mapper.locateCitation(owner, c.sourceId(), c.quote(), c.revision(), false))
                        .filter(Objects::nonNull).forEach(citations::add);
            }
            details.add(new Entry(operation + ":" + index, operation, Kind.READ, read.text(), List.copyOf(citations)));
        }
        return List.copyOf(details);
    }

    private List<Read> reads(ToolProgress tool) {
        if (!evidenceRead(tool) || !succeeded(tool)) return List.of();
        var reads = new LinkedHashMap<ReadKey, Read>();
        for (JsonNode part : tool.receipt().path("revisions")) addRead(reads, part, true);
        for (JsonNode part : tool.receipt().path("history")) {
            addRead(reads, part, false);
            for (JsonNode linked : part.path("laterApplicableRevisions")) addRead(reads, linked, true);
        }
        return List.copyOf(reads.values());
    }

    private void addRead(Map<ReadKey, Read> reads, JsonNode part, boolean isRevision) {
        var source = uuid(part.path("sourceId"));
        var item = uuid(part.path("itemId"));
        Integer revision = part.path("revision").isIntegralNumber() ? part.path("revision").asInt() : null;
        String quote = part.path("quote").asString("");
        String sourceVersion = part.path("sourceVersion").asString(null);
        if (source == null || quote.isBlank()) return;
        if (isRevision && (item == null || revision == null || revision < 1
                || !"PUBLISHED".equals(part.path("state").asString("PUBLISHED")))) return;
        String statement = isRevision ? part.path("statement").asString("") : quote;
        var entry = new Read(item, revision, source, sourceVersion, statement.isBlank() ? quote : statement, quote);
        var key = isRevision ? new ReadKey(item, revision, null, null, null) : new ReadKey(null, null, source, sourceVersion, quote);
        reads.putIfAbsent(key, entry);
    }

    private static boolean succeeded(ToolProgress tool) {
        return "SUCCEEDED".equals(tool.state()) && tool.receipt() != null
                && "SUCCEEDED".equals(tool.receipt().path("status").asString());
    }

    private static UUID uuid(JsonNode node) {
        if (!node.isString()) return null;
        try { return UUID.fromString(node.asString()); }
        catch (IllegalArgumentException invalid) { return null; }
    }
}
