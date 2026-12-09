package com.resumeagent.web;

import static org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers.pathMatchers;

import java.net.InetSocketAddress;
import java.util.Locale;
import java.util.Set;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.web.server.WebFilter;

@Configuration(proxyBeanMethods = false)
@EnableWebFluxSecurity
class LocalApiConfiguration {

    private static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "::1", "[::1]");

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    WebFilter localApiRequests() {
        return (exchange, chain) -> {
            InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
            InetSocketAddress host = exchange.getRequest().getHeaders().getHost();
            if (remote == null
                    || remote.getAddress() == null
                    || !remote.getAddress().isLoopbackAddress()
                    || host == null
                    || !LOCAL_HOSTS.contains(host.getHostString().toLowerCase(Locale.ROOT))) {
                exchange.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
                return exchange.getResponse().setComplete();
            }
            return chain.filter(exchange);
        };
    }

    @Bean
    SecurityWebFilterChain localApiSecurity(ServerHttpSecurity http) {
        return http.securityMatcher(pathMatchers("/api/**"))
                .authorizeExchange(exchanges -> exchanges.anyExchange().permitAll())
                .requestCache(ServerHttpSecurity.RequestCacheSpec::disable)
                .logout(ServerHttpSecurity.LogoutSpec::disable)
                .build();
    }
}
