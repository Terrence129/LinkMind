package com.linkmind.conversation.result;

import com.linkmind.Sha256;
import com.linkmind.account.AccountAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static com.linkmind.conversation.result.ResultRequest.uuid;

@RestController
@RequestMapping("/api")
record ResultController(AccountAccess accounts, ResultBindings bindings) {
    private static final String RESULT = "/turns/{turn}/results/{result}";

    @GetMapping(RESULT)
    ResponseEntity<Projection> read(HttpServletRequest request, @PathVariable String turn, @PathVariable String result) {
        return response(200, bindings.read(session(request), uuid(turn), uuid(result),
                ResultRequest.revision(request.getQueryString())));
    }

    @GetMapping(RESULT + "/recipients")
    ResponseEntity<List<Projection.Recipient>> recipients(HttpServletRequest request, @PathVariable String turn,
                                                          @PathVariable String result) {
        return response(200, bindings.recipients(session(request), uuid(turn), uuid(result),
                ResultRequest.revision(request.getQueryString())));
    }

    @GetMapping(RESULT + "/evidence/{item}")
    ResponseEntity<Projection.Detail> evidence(HttpServletRequest request, @PathVariable String turn,
                                                @PathVariable String result, @PathVariable String item) {
        if (!ResultPlan.localId(item)) throw new IllegalArgumentException();
        return response(200, bindings.evidence(session(request), uuid(turn), uuid(result),
                ResultRequest.revision(request.getQueryString()), item));
    }

    @PostMapping(RESULT + "/preview")
    ResponseEntity<Projection.Preview> preview(HttpServletRequest request, @PathVariable String turn,
                                                @PathVariable String result) throws IOException {
        return response(200, bindings.preview(session(request), uuid(turn), uuid(result),
                ResultRequest.preview(body(request))));
    }

    @PostMapping(RESULT + "/commands")
    ResponseEntity<Command.Receipt> command(HttpServletRequest request, @PathVariable String turn,
                                             @PathVariable String result) throws IOException {
        var receipt = bindings.command(session(request), uuid(turn), uuid(result), ResultRequest.command(body(request)));
        return response(switch (receipt.state()) {
            case "registered", "running" -> 202;
            default -> 200;
        }, receipt);
    }

    @GetMapping(RESULT + "/commands/{commandId}")
    ResponseEntity<Command.Receipt> status(HttpServletRequest request, @PathVariable String turn,
                                            @PathVariable String result, @PathVariable String commandId) {
        if (request.getQueryString() != null) throw new IllegalArgumentException();
        return response(200, bindings.status(session(request), uuid(turn), uuid(result), uuid(commandId)));
    }

    @PostMapping(RESULT + "/commands/{commandId}")
    ResponseEntity<Command.Receipt> reconcile(HttpServletRequest request, @PathVariable String turn,
                                               @PathVariable String result, @PathVariable String commandId) throws IOException {
        var session = session(request);
        var payload = body(request);
        if (!payload.isObject() || !payload.isEmpty()) throw new IllegalArgumentException();
        return response(200,bindings.reconcile(session,uuid(turn),uuid(result),uuid(commandId)));
    }

    @PostMapping("/conversations/{id}/results/check")
    ResponseEntity<List<ResultLink>> check(HttpServletRequest request, @PathVariable String id) throws IOException {
        return response(200, bindings.check(session(request), uuid(id), ResultRequest.checks(body(request))));
    }

    @PostMapping(RESULT + "/projections")
    ResponseEntity<Projection.Text> output(HttpServletRequest request, @PathVariable String turn,
                                            @PathVariable String result) throws IOException {
        return response(200, bindings.output(session(request), uuid(turn), uuid(result), ResultRequest.output(body(request))));
    }

    private ResultBindings.Session session(HttpServletRequest request) {
        String owner = accounts.requireWorkspace(request);
        var login = request.getSession(false);
        if (login == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        return new ResultBindings.Session(owner, Sha256.hex(login.getId()), () -> owner.equals(accounts.owner(login)));
    }

    private static JsonNode body(HttpServletRequest request) throws IOException {
        if (request.getQueryString() != null || request.getContentType() == null || request.getHeader("Content-Encoding") != null)
            throw new IllegalArgumentException();
        var type = MediaType.parseMediaType(request.getContentType());
        if (!MediaType.APPLICATION_JSON.equalsTypeAndSubtype(type)
                || type.getCharset() != null && !StandardCharsets.UTF_8.equals(type.getCharset()))
            throw new IllegalArgumentException();
        return ResultRequest.read(request.getInputStream());
    }

    private static <T> ResponseEntity<T> response(int status, T body) {
        return ResponseEntity.status(status).header("Cache-Control", "private, no-store")
                .header("X-Content-Type-Options", "nosniff").header("Cross-Origin-Resource-Policy", "same-origin")
                .contentType(MediaType.APPLICATION_JSON).body(body);
    }

    record Failure(String message, boolean retryable, String next) {}

    @ExceptionHandler(Exception.class)
    ResponseEntity<Failure> failure(Exception error) {
        int status = switch (error) {
            case ResponseStatusException expected -> expected.getStatusCode().value();
            case IllegalArgumentException invalid -> 422;
            case IOException malformed -> 422;
            case DataAccessException unavailable -> 503;
            default -> 500;
        };
        return response(status, switch (status) {
            case 401 -> new Failure("请重新登录", false, "login");
            case 403 -> new Failure("当前操作未获授权", false, "none");
            case 404 -> new Failure("找不到可用的结果", false, "none");
            case 409 -> new Failure("结果或操作已更新，请重新读取", false, "reload");
            case 410 -> new Failure("结果已过期，请重新获取资料", false, "none");
            case 422 -> new Failure("请检查输入和允许的操作", false, "correct");
            default -> new Failure("结果暂不可用，请重新核对状态", true, "check");
        });
    }
}
