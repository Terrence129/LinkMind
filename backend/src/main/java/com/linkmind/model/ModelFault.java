package com.linkmind.model;

import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Set;

/** The only upstream error fields retained. Never persist the response body or provider message. */
public record ModelFault(String reason, Integer httpStatus, String providerCode, String requestId, Long retryAfterMs) {
    private static final Set<String> TRANSIENT = Set.of("MODEL_SERVICE_UNAVAILABLE","MODEL_CONNECTION_LOST",
            "MODEL_RATE_LIMIT","STREAM_CLOSED","STREAM_TIMEOUT","MODEL_RESPONSE_FAILED","EMPTY_RESPONSE");

    public static boolean recoverable(String reason) {
        return reason != null && TRANSIENT.contains(reason);
    }

    public static ModelFault classify(Integer status, JsonNode error, String id, String retryAfter) {
        String type = error.path("type").asString("");
        String raw = error.path("code").asString("");
        String code = (raw.isBlank() ? type : raw).toLowerCase(Locale.ROOT);
        int http = status == null ? 0 : status;
        String reason = switch (code) {
            case "insufficient_quota", "billing_hard_limit_reached", "insufficient_balance", "quota_exceeded" -> "MODEL_QUOTA";
            case "invalid_api_key", "authentication_error", "permission_denied", "permission_error" -> "MODEL_AUTH";
            case "context_length_exceeded", "context_window_exceeded", "maximum_context_length_exceeded" -> "CONTEXT_FULL";
            case "rate_limit_exceeded", "rate_limit_error", "rate_limit_reached" -> "MODEL_RATE_LIMIT";
            case "server_error", "overloaded_error", "service_unavailable", "internal_error",
                    "internal_server_error", "timeout", "model_overloaded" -> "MODEL_SERVICE_UNAVAILABLE";
            case "invalid_request_error", "invalid_request", "invalid_parameter", "invalid_value",
                    "unsupported_parameter", "model_not_found", "content_filter", "content_policy_violation" -> "MODEL_REQUEST_REJECTED";
            default -> null;
        };
        // Only standard codes recognized above can be written to the audit record.
        String safeCode = reason == null ? null : code;
        // Status and the error type can be more specific than an opaque gateway code.
        if (http == 401 || http == 403) reason = "MODEL_AUTH";
        else if (http == 402 || "insufficient_quota".equals(type)) reason = "MODEL_QUOTA";
        else if (http == 413 || ("invalid_request_error".equals(type)
                && error.path("message").asString("").contains("maximum context length"))) reason = "CONTEXT_FULL";
        else if (http == 429 && !"MODEL_QUOTA".equals(reason)) reason = "MODEL_RATE_LIMIT";
        else if (http == 400 || http == 422 || "invalid_request_error".equals(type)) {
            if (reason == null || recoverable(reason)) reason = "MODEL_REQUEST_REJECTED";
        }
        if (reason == null) reason = switch (http) {
            case 0, 200 -> "MODEL_RESPONSE_FAILED";
            case 408, 500, 502, 503, 504, 529 -> "MODEL_SERVICE_UNAVAILABLE";
            default -> "MODEL_HTTP_ERROR";
        };
        return new ModelFault(reason,status,safeCode,requestId(id),delay(retryAfter, Instant.now()));
    }

    private static String requestId(String id) {
        return id != null && id.matches("(?:req[_-][a-zA-Z0-9_-]{4,96}|[a-fA-F0-9-]{16,64})") ? id : null;
    }

    static ModelFault withHeaders(String reason, ModelFault event, java.net.http.HttpResponse<?> response) {
        var id = requestId(response.headers().firstValue("x-request-id").orElse(null));
        var wait = delay(response.headers().firstValue("retry-after").orElse(null), Instant.now());
        if (event != null) {
            if (id == null) id = event.requestId();
            if (event.retryAfterMs()!=null && (wait==null || wait < event.retryAfterMs())) wait = event.retryAfterMs();
        }
        return new ModelFault(reason,response.statusCode(),event == null ? null : event.providerCode(),id,wait);
    }

    static Long delay(String header, Instant now) {
        if (header == null || header.isBlank()) return null;
        try {
            if (header.matches("[0-9]+")) return Math.multiplyExact(Long.parseLong(header),1000L);
            Instant date = ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return Math.max(0L,date.toEpochMilli()-now.toEpochMilli());
        } catch (NumberFormatException | ArithmeticException overflow) {
            return Long.MAX_VALUE;
        } catch (DateTimeParseException invalid) {
            return null;
        }
    }

    public static ModelClient.Result stream(JsonNode event, JsonNode error, JsonNode usage) {
        var fault = classify(null,error,event.path("request_id").asString(null),error.path("retry_after").asString(null));
        return ModelClient.Result.failed(fault,usage);
    }
}
