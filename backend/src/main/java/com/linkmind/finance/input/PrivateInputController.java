package com.linkmind.finance.input;

import com.linkmind.account.AccountAccess;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/conversations/{id}/private-inputs")
record PrivateInputController(AccountAccess accounts, PrivateInputs inputs) {
    private String owner(HttpServletRequest request) {
        if (request.getQueryString()!=null) throw PrivateImport.invalid();
        return accounts.requireWorkspace(request);
    }

    @PostMapping(consumes=MediaType.APPLICATION_JSON_VALUE)
    PrivateInput upload(HttpServletRequest request,@PathVariable UUID id) throws IOException {
        String owner=owner(request);
        inputs.preflight(owner,id);
        return inputs.upload(owner,id,PrivateImport.request(request.getInputStream(),PrivateInput.Upload.class));
    }

    @GetMapping
    List<PrivateInput.Series> observed(HttpServletRequest request,@PathVariable UUID id) {
        return inputs.observed(owner(request),id);
    }

    @GetMapping("/{ref}")
    PrivateInput inspect(HttpServletRequest request,@PathVariable UUID id,@PathVariable UUID ref) {
        return inputs.inspect(owner(request),id,ref);
    }

    @PostMapping(value="/{ref}/confirm",consumes=MediaType.APPLICATION_JSON_VALUE)
    PrivateInput confirm(HttpServletRequest request,@PathVariable UUID id,@PathVariable UUID ref) throws IOException {
        return inputs.confirm(owner(request),id,ref,PrivateImport.request(request.getInputStream(),PrivateInput.Confirm.class));
    }

    @DeleteMapping("/{ref}")
    PrivateInput revoke(HttpServletRequest request,@PathVariable UUID id,@PathVariable UUID ref) {
        return inputs.revoke(owner(request),id,ref);
    }

    @ExceptionHandler(RuntimeException.class)
    void rejected(RuntimeException failure, HttpServletResponse response) {
        // Data access and parsing errors may contain an extracted value. Never echo them.
        response.setStatus(failure instanceof ResponseStatusException status
                ? status.getStatusCode().value() : HttpStatus.SERVICE_UNAVAILABLE.value());
    }

    /** Before Spring's multipart resolver: rejecting multipart in the controller would be too late. */
    @Component
    @Order(Ordered.HIGHEST_PRECEDENCE)
    static final class BodyGuard extends OncePerRequestFilter {
        @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)
                throws ServletException,IOException {
            boolean restricted=request.getServletPath().contains("/private-inputs");
            if (restricted) response.setHeader("Cache-Control","no-store");
            if (restricted && request.getContentType()!=null) {
                try {
                    var type=MediaType.parseMediaType(request.getContentType());
                    if (!MediaType.APPLICATION_JSON.equalsTypeAndSubtype(type) || request.getHeader("Content-Encoding")!=null
                            || type.getCharset()!=null && !StandardCharsets.UTF_8.equals(type.getCharset())) {
                        response.setStatus(415);
                        return;
                    }
                } catch (IllegalArgumentException invalid) {
                    response.setStatus(415);
                    return;
                }
                if (request.getContentLengthLong()>PrivateImport.LIMIT) {
                    response.setStatus(413);
                    return;
                }
            }
            chain.doFilter(request,response);
        }
    }
}
