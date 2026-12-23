package com.linkmind.finance.input;

import com.linkmind.Sha256;
import com.linkmind.finance.input.PrivateInput.*;
import com.linkmind.finance.portfolio.Portfolio;
import com.linkmind.finance.portfolio.PortfolioExposure;
import com.linkmind.finance.portfolio.PortfolioPerformance;
import com.linkmind.finance.portfolio.Portfolio.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.regex.Pattern;

/** Bounded, local-only parsing. No user-controlled diagnostic or Jackson exception reaches a log or response. */
final class PrivateImport {
    static final int LIMIT = 16 * 1024 * 1024;
    static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder().streamReadConstraints(
            StreamReadConstraints.builder().maxDocumentLength(LIMIT).maxNestingDepth(10).maxNameLength(64)
                    .maxTokenCount(650_000).maxNumberLength(48).maxStringLength(LIMIT).build()).build())
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.USE_NULL_FOR_MISSING_REFERENCE_VALUES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT).build();
    private static final Pattern DECIMAL = Pattern.compile("-?(0|[1-9][0-9]{0,37})(\\.[0-9]{1,24})?");
    private static final Set<String> NUMBERS = Set.of("quantity","cash","cost","price","multiplier","rate","splitRatio","cashPerShare","amount","before","weight");
    private static final Set<String> TIMES = Set.of("asOf","observedAt","receivedAt","corporateActionBasis","effectiveAt","at");
    private static final Set<String> SESSIONS = Set.of("regular","pre","post","closed","auction","unknown");

    record Parsed(Portfolio portfolio, Market market) {
        @Override public String toString() { return "Parsed[private]"; }
    }

    static <T> T request(InputStream body, Class<T> type) {
        int limit = type == Confirm.class ? 512 : LIMIT;
        try {
            byte[] bytes = body.readNBytes(limit + 1);
            if (bytes.length > limit) throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE,"私密输入超过大小限制");
            JsonNode root = JSON.readTree(bytes);
            require(root != null && root.isObject());
            require(uuid(root.path("operationId")));
            if (type == Upload.class) {
                require(root.path("kind").isString() && root.path("retention").isString() && root.path("data").isObject());
                var purposes = root.path("purposes");
                require(purposes.isArray() && purposes.size() <= Purpose.values().length
                        && purposes.values().stream().allMatch(JsonNode::isString));
                var upload = JSON.treeToValue(root, Upload.class);
                // Consent names must be literal. Never coerce an ordinal or a padded string into a permission.
                require(upload.kind().name().equals(root.get("kind").asString())
                        && upload.retention().name().equals(root.get("retention").asString()));
                for (int i=0; i<purposes.size(); i++)
                    require(upload.purposes().get(i).name().equals(purposes.get(i).asString()));
                require(upload.purposes().containsAll(List.of(Purpose.display, Purpose.calculate))
                        && new HashSet<>(upload.purposes()).size() == upload.purposes().size());
                boolean observe = upload.purposes().contains(Purpose.observe);
                require(!observe || upload.kind()==PrivateInput.Kind.filing && upload.retention()==Retention.saved
                        && upload.data().path("format").isString() && "json".equals(upload.data().get("format").asString()));
                if (upload.data().has("seriesRef")) require(observe && uuid(upload.data().get("seriesRef")));
                return type.cast(upload);
            }
            require(type == Confirm.class && root.path("expectedRev").isIntegralNumber());
            return JSON.treeToValue(root, type);
        } catch (ResponseStatusException e) {
            throw e;
        } catch (IOException | RuntimeException invalid) {
            throw invalid();
        }
    }

    static String fingerprint(Upload upload) {
        // Only saved and explicitly authorized imports persist this digest. Property order is irrelevant.
        return Sha256.hex(JSON.writeValueAsBytes(List.of(upload.kind(), upload.retention(),
                new TreeSet<>(upload.purposes()), canonical(upload.data()))));
    }

    private static Object canonical(JsonNode data) {
        if (data.isObject()) {
            var sorted = new TreeMap<String,Object>();
            data.forEachEntry((name,value) -> sorted.put(name,canonical(value)));
            return sorted;
        }
        if (data.isArray()) return data.values().stream().map(PrivateImport::canonical).toList();
        return data;
    }

    static Parsed positions(Upload upload, UUID ref, Instant receivedAt) {
        try {
            JsonNode data = upload.data();
            verify(data);
            Instant asOf = OffsetDateTime.parse(data.path("asOf").asString()).toInstant();
            require(!asOf.isAfter(receivedAt));
            Portfolio portfolio = null;
            if (upload.kind() == PrivateInput.Kind.portfolio) {
                require(Set.of("asOf","positions","baseCurrency","quotes","fx","actions","ledger","funds").containsAll(data.propertyNames()));
                portfolio = new Portfolio(ref, asOf, data.path("baseCurrency").asString(),
                        rows(data,"positions", Position.class), rows(data,"ledger", PortfolioPerformance.Entry.class),
                        rows(data,"funds", PortfolioExposure.Fund.class));
            } else {
                String field = switch (upload.kind()) {
                    case quote -> "quotes";
                    case action -> "actions";
                    case fx -> "fx";
                    default -> throw invalid();
                };
                require(Set.of("asOf",field).equals(new HashSet<>(data.propertyNames())) && data.path(field).size()>0);
            }
            var market = new Market(asOf,rows(data,"quotes", Quote.class),rows(data,"fx", Fx.class),
                    rows(data,"actions", Action.class));
            if (portfolio!=null) {
                var units = new HashMap<UUID,String>();
                portfolio.positions().stream().filter(p -> p.instrument()!=null).forEach(p -> {
                    String prior = units.putIfAbsent(p.instrument(),p.currency());
                    require(prior==null || prior.equals(p.currency()));
                });
                for (var quote : market.quotes()) require(quote.currency().equals(units.get(quote.instrument())));
                for (var event : market.actions()) require(event.currency().equals(units.get(event.instrument())));
            }
            return new Parsed(portfolio,market);
        } catch (RuntimeException invalid) {
            throw invalid();
        }
    }

    private static <T> List<T> rows(JsonNode data, String name, Class<T> type) {
        JsonNode rows = data.get(name);
        if (rows == null) return List.of();
        require(rows.isArray() && rows.size()<=10_000);
        return rows.values().stream().map(row -> {
            require(row.isObject());
            return JSON.treeToValue(row, type);
        }).toList();
    }

    private static void verify(JsonNode data) {
        data.forEachEntry((key,value) -> {
            if (value.isObject()) {
                require(key.equals("tick") || key.equals("fx"));
                verify(value);
            } else if (value.isArray()) {
                require(Set.of("positions","quotes","fx","actions","ledger","funds","parts").contains(key));
                value.forEach(PrivateImport::verify);
            } else if (!value.isNull()) {
                require(value.isString());
                String text = value.asString();
                require(!text.isBlank() && text.length()<=120 && text.chars().noneMatch(Character::isISOControl));
                if (NUMBERS.contains(key)) require(DECIMAL.matcher(text).matches());
                if (TIMES.contains(key)) require(OffsetDateTime.parse(text).getNano()%1000==0);
                if (key.equals("instrument") || key.equals("positionId")) require(uuid(value));
                if (key.equals("delayStatus")) require(!text.equals("realtime"));
                if (key.equals("session")) require(SESSIONS.contains(text));
            }
        });
    }

    private static boolean uuid(JsonNode value) {
        return value.isString() && UUID.fromString(value.asString()).toString().equalsIgnoreCase(value.asString());
    }

    static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
                "无法核对私密材料，请检查格式、单位、证券、时点和重复行");
    }

    static void require(boolean condition) {
        if (!condition) throw invalid();
    }
}
