package com.resumeagent.agent;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.client.reactive.JdkClientHttpConnector;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@RestController
@RequestMapping("/api/settings/model")
final class ModelSettingsController {

    private static final String CONNECTION_ERROR = "模型连接失败，请检查 Base URL、模型名称和 API Key。";
    private final ModelConfiguration models;
    private final WebClient probeClient;

    ModelSettingsController(ModelConfiguration models) {
        this.models = models;
        this.probeClient =
                WebClient.builder()
                        .clientConnector(new JdkClientHttpConnector(models.httpClient()))
                        .build();
    }

    @GetMapping
    ModelSettingsView settings() {
        return models.settings();
    }

    @PutMapping
    Mono<ModelSettingsView> save(@RequestBody ModelSettingsInput input) {
        return Mono.fromCallable(() -> models.save(input)).subscribeOn(Schedulers.boundedElastic());
    }

    @PostMapping("/test")
    Mono<Map<String, String>> test(@RequestBody ModelSettingsInput input) {
        ModelSettingsInput candidate = models.validate(input);
        var endpoint = URI.create(candidate.baseUrl() + ModelConfiguration.CHAT_COMPLETIONS_PATH);
        var body = new HashMap<>(ModelConfiguration.providerOptions(endpoint));
        body.put("model", candidate.model());
        body.put("messages", List.of(Map.of("role", "user", "content", "Reply with OK.")));
        body.put("stream", false);
        body.put("max_tokens", 64);
        return probeClient
                .post()
                .uri(endpoint)
                .headers(headers -> headers.setBearerAuth(candidate.apiKey()))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .exchangeToMono(
                        response ->
                                response.statusCode().is2xxSuccessful()
                                        ? response.bodyToMono(JsonNode.class)
                                        : Mono.empty())
                .filter(ModelSettingsController::hasReply)
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("Missing model reply")))
                .timeout(Duration.ofSeconds(15))
                .map(reply -> Map.of("message", "模型连接成功。"))
                .onErrorMap(
                        failure ->
                                new ResponseStatusException(
                                        HttpStatus.BAD_GATEWAY, CONNECTION_ERROR));
    }

    @ExceptionHandler(ResponseStatusException.class)
    ProblemDetail settingsError(ResponseStatusException failure) {
        return failure.getBody();
    }

    private static boolean hasReply(JsonNode response) {
        JsonNode content = response.path("choices").path(0).path("message").path("content");
        return content.isTextual() && !content.textValue().isBlank();
    }
}
