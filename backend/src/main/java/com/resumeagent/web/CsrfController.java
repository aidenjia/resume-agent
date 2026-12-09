package com.resumeagent.web;

import org.springframework.security.web.server.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/api")
class CsrfController {

    @GetMapping("/csrf")
    Mono<CsrfView> csrf(ServerWebExchange exchange) {
        Mono<CsrfToken> token = exchange.getRequiredAttribute(CsrfToken.class.getName());
        return token.map(value -> new CsrfView(value.getToken(), value.getHeaderName()));
    }

    record CsrfView(String token, String headerName) {}
}
