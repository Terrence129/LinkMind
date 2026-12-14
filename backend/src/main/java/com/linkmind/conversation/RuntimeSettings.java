package com.linkmind.conversation;

import com.linkmind.model.ModelCatalog;
import com.linkmind.model.ModelCatalog.AvailableModel;
import com.linkmind.model.ModelCatalog.Choice;
import com.linkmind.model.ModelCatalog.Settings;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Service
public class RuntimeSettings {
    private static final int OPENAI_WINDOW = 1_050_000;
    private static final int OPENAI_OUTPUT = 128_000;
    private final ConversationMapper mapper;
    private final ObjectMapper json;
    private final Budget budget;
    private final Context context;
    private final Map<Choice, Capacity> configured;
    private final Capacity custom;
    private final Map<String, Ceiling> ceilings;

    public record ReadLimits(int searches, int stalledBatches) {
        public ReadLimits {
            if (searches < 1 || stalledBatches < 1) throw new IllegalArgumentException("Invalid read limits");
        }
    }

    public record Ceiling(int steps, int seconds, ReadLimits reads) {
        Ceiling(Environment env, String prefix) {
            this(number(env, prefix + ".steps"), number(env, prefix + ".seconds"),
                    new ReadLimits(number(env, prefix + ".searches"), number(env, "runtime.stalled-batches")));
            if (steps < 1 || seconds < 1) throw new IllegalArgumentException("Invalid " + prefix);
        }
    }

    public Settings bounded(String entry, Settings settings) {
        if (settings.readLimits() != null) return settings;
        var ceiling = ceilings.get(entry);
        return new Settings(settings.url(), settings.idleSeconds(), settings.protocol(), settings.thinking(),
                Math.min(settings.maxSteps(), ceiling.steps()), Math.min(settings.turnSeconds(), ceiling.seconds()),
                settings.toolParallelism(), settings.costUsd(), settings.context(), settings.capacity(),
                settings.reasoningEffort(), settings.reasoningEfforts(), ceiling.reads());
    }

    public RuntimeSettings(ConversationMapper mapper, ObjectMapper json, Environment env) {
        this.mapper = mapper;
        this.json = json;
        var personal = new Ceiling(env, "runtime.personal");
        ceilings = Map.of("MAIN", personal, "CHAT", personal, "EXTERNAL", new Ceiling(env, "runtime.external"),
                "WORKER", new Ceiling(env, "runtime.worker"));
        budget = new Budget(number(env, "runtime.max-steps"), number(env, "runtime.turn-timeout-seconds"),
                number(env, "model.idle-seconds"), number(env, "runtime.tool-parallelism"),
                env.getRequiredProperty("linkmind.runtime.cost-usd", BigDecimal.class));
        context = new Context(env.getRequiredProperty("linkmind.context.auto-compact", Boolean.class),
                number(env, "context.threshold-percent"), number(env, "context.retain-percent"),
                number(env, "context.output-tokens"), number(env, "context.headroom-tokens"),
                number(env, "context.summary-tokens"), number(env, "context.compact-retries"),
                number(env, "context.overflow-retries"));
        validate(budget, context, false);
        int window = number(env, "context.custom-window");
        int output = number(env, "context.custom-max-output");
        custom = window == 0 && output == 0 ? null : validate(new Capacity(window, output, null, null, null, null, null));
        var models = new LinkedHashMap<Choice, Capacity>();
        String supplied = env.getRequiredProperty("linkmind.context.model-capabilities");
        if (!supplied.isBlank()) {
            JsonNode root = json.readTree(supplied);
            if (!root.isArray()) throw new IllegalArgumentException("LINKMIND_MODEL_CAPABILITIES must be an array");
            for (JsonNode item : root) {
                var entry = json.treeToValue(item, ConfiguredCapacity.class);
                if (entry.provider() == null || entry.model() == null || entry.capacity() == null
                        || models.putIfAbsent(new Choice(entry.provider(), entry.model()), validate(entry.capacity())) != null) {
                    throw new IllegalArgumentException("Invalid or duplicate model in LINKMIND_MODEL_CAPABILITIES");
                }
            }
        }
        configured = Map.copyOf(models);
    }

    private static int number(Environment env, String key) {
        return env.getRequiredProperty("linkmind." + key, Integer.class);
    }

    // An empty provider reserves account settings. The empty model key holds the budget.
    private static final String MODEL_DEFAULT = "default-model";
    public record ModelDefault(Choice choice, String effort) {}

    public List<AvailableModel> models(String owner, List<AvailableModel> catalog) {
        for (var row : mapper.readSettings(owner, "", MODEL_DEFAULT)) {
            if (MODEL_DEFAULT.equals(row.model())) return prefer(catalog, json.readValue(row.settings(), ModelDefault.class)).orElse(catalog);
        }
        return catalog;
    }

    private Optional<List<AvailableModel>> prefer(List<AvailableModel> catalog, ModelDefault value) {
        for (var model : catalog) {
            if (!new Choice(model.provider(), model.model()).equals(value.choice())) continue;
            var ordered = new ArrayList<>(catalog);
            ordered.remove(model);
            ordered.addFirst(model.prefer(value.effort()));
            return Optional.of(ordered);
        }
        return Optional.empty();
    }

    public List<AvailableModel> saveDefault(String owner, ModelCatalog models, ModelDefault value) {
        var catalog = models.availableModels();
        if (value.choice() == null) {
            mapper.deleteSettings(owner, "", MODEL_DEFAULT);
            return catalog;
        }
        var ordered = prefer(catalog, value).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.BAD_REQUEST, "所选模型不可用"));
        snapshot(owner, value.choice(), models.settings(value.choice(), value.effort()));
        mapper.writeSettings(owner, "", MODEL_DEFAULT, json.writeValueAsString(value));
        return ordered;
    }

    public View view(String owner, Choice choice, Settings route) {
        Budget currentBudget = budget;
        Context currentContext = context;
        for (var row : mapper.readSettings(owner, choice.provider(), choice.model())) {
            if (row.provider().isEmpty()) currentBudget = json.readValue(row.settings(), Budget.class);
            else currentContext = json.readValue(row.settings(), Context.class);
        }
        Capacity capacity = capacity(choice, route);
        Effective effective = capacity == null ? null : currentContext.effective(capacity);
        return new View(currentBudget, currentContext, capacity, effective, ceilings);
    }

    public Settings snapshot(String owner, Choice choice, Settings route) {
        View view = view(owner, choice, route);
        if (view.capacity() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请先在后端配置此模型的窗口和输出上限");
        }
        requireEffective(view.effective());
        if (view.budget().costUsd().signum() > 0 && !view.capacity().priced()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "该模型缺少计价配置，请关闭费用限制或补齐价格");
        }
        // 入队时冻结预算和窗口参数，稍后修改页面设置只影响新建的轮次。
        return new Settings(route.url(), view.budget().idleSeconds(), route.protocol(), route.thinking(),
                view.budget().maxSteps(), view.budget().turnSeconds(), view.budget().toolParallelism(),
                view.budget().costUsd(), view.context(), view.capacity(), route.reasoningEffort(), route.reasoningEfforts(), null);
    }

    @Transactional
    public View save(String owner, Choice choice, Settings route, Update input) {
        if (Boolean.TRUE.equals(input.resetBudget())) mapper.deleteSettings(owner, "", "");
        if (Boolean.TRUE.equals(input.resetContext())) mapper.deleteSettings(owner, choice.provider(), choice.model());
        if (input.budget() != null || input.context() != null) {
            try {
                validate(input.budget(), input.context(), true);
            } catch (IllegalArgumentException failure) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, failure.getMessage());
            }
            Capacity capacity = capacity(choice, route);
            if (input.context() != null) {
                if (capacity == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "此模型缺少窗口与输出配置");
                requireEffective(input.context().effective(capacity));
            }
            if (input.budget() != null && input.budget().costUsd().signum() > 0 && (capacity == null || !capacity.priced())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "该模型没有计价配置");
            }
            if (input.budget() != null) mapper.writeSettings(owner, "", "", json.writeValueAsString(input.budget()));
            if (input.context() != null) {
                mapper.writeSettings(owner, choice.provider(), choice.model(), json.writeValueAsString(input.context()));
            }
        }
        return view(owner, choice, route);
    }

    private static void requireEffective(Effective effective) {
        if (effective.retain() < 1 || effective.retain() >= effective.trigger() || effective.summaryInput() < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前窗口与输出、余量或保留比例的组合无效");
        }
    }

    private Capacity capacity(Choice choice, Settings route) {
        Capacity override = configured.get(choice);
        if (override != null) return override;
        if (choice.provider().equals("OpenAI") && route.url().equals("https://api.openai.com/v1/responses")) {
            return switch (choice.model()) {
                case "gpt-6.2-astra" -> rate(OPENAI_WINDOW, OPENAI_OUTPUT, 922_000, "8", "40", 272_000);
                case "gpt-6.2-sol", "gpt-6.1-sol", "gpt-6-sol" -> rate(OPENAI_WINDOW, OPENAI_OUTPUT, 922_000, "2", "10", 272_000);
                case "gpt-6.1-terra" -> rate(OPENAI_WINDOW, OPENAI_OUTPUT, 922_000, "1", "5", 272_000);
                case "gpt-6-astra" -> rate(OPENAI_WINDOW, OPENAI_OUTPUT, 922_000, "10", "50", 272_000);
                case "gpt-6-luna" -> rate(OPENAI_WINDOW, OPENAI_OUTPUT, 922_000, "0.1", "0.5", 272_000);
                default -> custom;
            };
        }
        if (choice.provider().equals("DeepSeek") && route.url().equals("https://api.deepseek.com/chat/completions")) {
            return switch (choice.model()) {
                case "deepseek-v4-pro" -> rate(1_000_000, 384_000, null, "1.32", "3.96", 0);
                case "deepseek-flash" -> rate(1_000_000, 384_000, null, "0.3", "1.2", 0);
                default -> custom;
            };
        }
        return custom;
    }

    private static Capacity rate(int window, int output, Integer maxInput, String inputPrice, String outputPrice, int longInput) {
        return new Capacity(window, output, maxInput, new BigDecimal(inputPrice), new BigDecimal(outputPrice),
                longInput == 0 ? null : longInput, null);
    }

    private static Capacity validate(Capacity capacity) {
        if (capacity.window() <= 0 || capacity.maxOutput() <= 0 || capacity.maxOutput() >= capacity.window()
                || (capacity.maxInput() != null && (capacity.maxInput() <= 0 || capacity.maxInput() > capacity.window()))
                || (capacity.longInput() != null && capacity.longInput() <= 0)
                || (capacity.inputPerMillion() != null && capacity.inputPerMillion().signum() < 0)
                || (capacity.outputPerMillion() != null && capacity.outputPerMillion().signum() < 0)
                || (capacity.cachedInputPerMillion() != null && capacity.cachedInputPerMillion().signum() < 0)) {
            throw new IllegalArgumentException("Invalid capacity in LINKMIND_MODEL_CAPABILITIES or LINKMIND_CUSTOM_CONTEXT_WINDOW");
        }
        return capacity;
    }

    private static void validate(Budget budget, Context context, boolean ui) {
        if (budget != null) {
            range(budget.maxSteps(), 1, 1000, "LINKMIND_MAX_STEPS");
            range(budget.turnSeconds(), ui ? 60 : 1, 7200, "LINKMIND_TURN_TIMEOUT_SECONDS");
            if (ui && budget.turnSeconds() % 60 != 0) throw new IllegalArgumentException("执行时间须按整分钟设置");
            range(budget.idleSeconds(), ui ? 10 : 1, 600, "LINKMIND_STREAM_IDLE_SECONDS");
            range(budget.toolParallelism(), 1, 16, "LINKMIND_TOOL_PARALLELISM");
            if (budget.costUsd() == null || budget.costUsd().signum() < 0
                    || budget.costUsd().compareTo(BigDecimal.valueOf(100)) > 0 || budget.costUsd().stripTrailingZeros().scale() > 2) {
                throw new IllegalArgumentException("LINKMIND_TURN_COST_USD 允许 0 或 0.01–100 美元，精确到分");
            }
        }
        if (context != null) {
            range(context.thresholdPercent(), 50, 95, "LINKMIND_COMPACT_THRESHOLD_PERCENT");
            range(context.retainPercent(), 5, 40, "LINKMIND_COMPACT_RETAIN_PERCENT");
            range(context.outputTokens(), 256, 32768, "LINKMIND_OUTPUT_TOKENS");
            range(context.headroomTokens(), 256, 16384, "LINKMIND_CONTEXT_HEADROOM_TOKENS");
            range(context.summaryTokens(), 256, 8192, "LINKMIND_SUMMARY_TOKENS");
            range(context.compactRetries(), 0, 1, "LINKMIND_COMPACT_RETRIES");
            range(context.overflowRetries(), 0, 1, "LINKMIND_OVERFLOW_RETRIES");
        }
    }

    private static void range(int value, int minimum, int maximum, String field) {
        if (value < minimum || value > maximum) {
            throw new IllegalArgumentException(field + " 须在 " + minimum + "–" + maximum + " 之间");
        }
    }

    public record Budget(int maxSteps, int turnSeconds, int idleSeconds, int toolParallelism, BigDecimal costUsd) {}

    public record Context(boolean autoCompact, int thresholdPercent, int retainPercent, int outputTokens, int headroomTokens,
                          int summaryTokens, int compactRetries, int overflowRetries) {
        public Effective effective(Capacity capacity) {
            int output = Math.min(outputTokens, capacity.maxOutput());
            int summary = Math.min(summaryTokens, capacity.maxOutput());
            int messages = capacity.window() - output;
            int hard = capacity.inputLimit(output);
            int trigger = (int) Math.min((long) capacity.window() * thresholdPercent / 100, hard - headroomTokens);
            int retain = (int) ((long) messages * retainPercent / 100);
            return new Effective(output, summary, hard, trigger, retain, capacity.inputLimit(summary) - headroomTokens);
        }
    }

    public record Effective(int output, int summaryOutput, int hardInput, int trigger, int retain, int summaryInput) {}

    public record Capacity(int window, int maxOutput, Integer maxInput, BigDecimal inputPerMillion, BigDecimal outputPerMillion,
                           Integer longInput, BigDecimal cachedInputPerMillion) {
        public boolean priced() {
            return inputPerMillion != null && outputPerMillion != null;
        }

        public int inputLimit(int output) {
            return Math.min(window - output, maxInput == null ? window : maxInput);
        }

        public BigDecimal estimateCost(JsonNode usage) {
            if (!priced() || usage == null) return null;
            long input = usage.path("input_tokens").asLong(usage.path("prompt_tokens").asLong(-1));
            long output = usage.path("output_tokens").asLong(usage.path("completion_tokens").asLong(-1));
            if (input < 0 || output < 0) return null;
            long cached = cachedInputPerMillion == null ? 0 : Math.clamp(
                    usage.path("input_tokens_details").path("cached_tokens").asLong(
                            usage.path("prompt_cache_hit_tokens").asLong(0)), 0, input);
            return price(input, output, cached);
        }

        public BigDecimal maximumCost(int output) {
            if (!priced() || output > maxOutput || inputLimit(output) <= 0) return null;
            int input = inputLimit(output);
            return price(input, output, cachedInputPerMillion != null && cachedInputPerMillion.compareTo(inputPerMillion) > 0 ? input : 0);
        }

        private BigDecimal price(long input, long output, long cached) {
            boolean longRequest = longInput != null && input > longInput;
            BigDecimal inputCost = inputPerMillion.multiply(BigDecimal.valueOf(input - cached));
            if (cached > 0) inputCost = inputCost.add(cachedInputPerMillion.multiply(BigDecimal.valueOf(cached)));
            BigDecimal outputCost = outputPerMillion.multiply(BigDecimal.valueOf(output));
            if (longRequest) {
                inputCost = inputCost.multiply(BigDecimal.TWO);
                outputCost = outputCost.multiply(new BigDecimal("1.5"));
            }
            return inputCost.add(outputCost).movePointLeft(6);
        }
    }

    public record ConfiguredCapacity(String provider, String model, Capacity capacity) {}
    public record View(Budget budget, Context context, Capacity capacity, Effective effective, Map<String, Ceiling> ceilings) {}
    public record Update(Budget budget, Context context, Boolean resetBudget, Boolean resetContext) {}
}
