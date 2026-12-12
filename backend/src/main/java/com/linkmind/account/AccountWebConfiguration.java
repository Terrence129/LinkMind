package com.linkmind.account;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.Set;

@Configuration(proxyBeanMethods = false)
class AccountWebConfiguration implements WebMvcConfigurer {
    private static final Set<String> READ = Set.of("GET", "HEAD", "OPTIONS");
    private static final Set<String> PUBLIC_POST = Set.of("/api/session", "/api/session/register", "/api/session/recover");
    private final AccountAccess access;
    private final String origin;

    AccountWebConfiguration(AccountAccess access, @Value("${linkmind.web.origin}") String origin) {
        this.access = access;
        this.origin = origin;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                response.setHeader("Cache-Control", "no-store");
                String path = request.getRequestURI();
                String method = request.getMethod();
                if (!READ.contains(method) && !origin.equals(request.getHeader("Origin"))) {
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请求来源不受信任");
                }
                if ("GET".equals(method) && (path.equals("/api/health") || path.equals("/api/connectors/oauth/callback"))) return true;
                if ("POST".equals(method) && PUBLIC_POST.contains(path)) return true;
                access.requireOwner(request);
                return true;
            }
        }).addPathPatterns("/api/**");
    }
}
