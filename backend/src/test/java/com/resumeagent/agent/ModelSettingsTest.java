package com.resumeagent.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.sqlite.SQLiteDataSource;

class ModelSettingsTest {

    @TempDir Path dataDirectory;

    private JdbcTemplate jdbc;
    private WebTestClient client;

    @BeforeEach
    void openWorkspace() {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + dataDirectory.resolve("settings.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/004-model-settings.sql"))
                .execute(source);
        jdbc = new JdbcTemplate(source);
        client = settingsClient();
    }

    @Test
    void persistsConfigurationWithoutReturningOrStoringPlaintextKey() {
        client.get()
                .uri("/api/settings/model")
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .json(
                        """
                      {"configured":false,"baseUrl":"","model":"","hasApiKey":false}
                      """);
        settings(
                        "/api/settings/model",
                        "https://EXAMPLE.test:443/v1/",
                        "first-model",
                        "fixture-key")
                .expectStatus()
                .isOk()
                .expectBody()
                .json(
                        """
                      {"configured":true,"baseUrl":"https://example.test/v1","model":"first-model","hasApiKey":true}
                      """,
                        JsonCompareMode.STRICT);

        byte[] ciphertext =
                jdbc.queryForObject("SELECT encrypted_key FROM model_settings", byte[].class);
        assertThat(ciphertext).isNotNull();
        assertThat(new String(ciphertext, StandardCharsets.ISO_8859_1))
                .doesNotContain("fixture-key");

        client = settingsClient();
        settings("/api/settings/model", "https://example.test/v1", "second-model", null)
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.model")
                .isEqualTo("second-model");
        settings("/api/settings/model", "https://other.example.test/v1", "other-model", null)
                .expectStatus()
                .isBadRequest();
        settings("/api/settings/model", "http://other.example.test/v1", "other-model", "new-key")
                .expectStatus()
                .isBadRequest();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void missingOrTruncatedKeyFileLeavesSettingsRecoverable(boolean truncate) throws Exception {
        String endpoint = "https://example.test/v1";
        settings("/api/settings/model", endpoint, "first-model", "fixture-key")
                .expectStatus()
                .isOk();
        Path keyFile = dataDirectory.resolve("app/model-settings.key");
        if (truncate) {
            Files.write(keyFile, new byte[] {1, 2});
        } else {
            Files.delete(keyFile);
        }
        client = settingsClient();
        client.get()
                .uri("/api/settings/model")
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .json(
                        """
                      {"configured":false,"baseUrl":"https://example.test/v1","model":"first-model","hasApiKey":false}
                      """,
                        JsonCompareMode.STRICT);
        settings("/api/settings/model", endpoint, "first-model", null)
                .expectStatus()
                .isBadRequest();
        settings("/api/settings/model", endpoint, "first-model", "replacement-key")
                .expectStatus()
                .isOk();
        client = settingsClient();
        client.get()
                .uri("/api/settings/model")
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.configured")
                .isEqualTo(true);
    }

    @Test
    void connectionTestUsesDraftWithoutSavingAndNeverFollowsRedirects() throws Exception {
        var body = new AtomicReference<String>();
        var authorization = new AtomicReference<String>();
        var redirectReceived = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/v1/chat/completions",
                exchange -> {
                    try (exchange) {
                        body.set(
                                new String(
                                        exchange.getRequestBody().readAllBytes(),
                                        StandardCharsets.UTF_8));
                        authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                        byte[] answer =
                                """
                    {"choices":[{"message":{"role":"assistant","content":"OK"}}]}
                    """
                                        .getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(200, answer.length);
                        exchange.getResponseBody().write(answer);
                    }
                });
        server.createContext(
                "/redirect/chat/completions",
                exchange -> {
                    try (exchange) {
                        exchange.getResponseHeaders().set("Location", "/sensitive");
                        exchange.sendResponseHeaders(307, -1);
                    }
                });
        server.createContext(
                "/sensitive",
                exchange -> {
                    try (exchange) {
                        redirectReceived.set(exchange.getRequestMethod());
                        exchange.sendResponseHeaders(500, -1);
                    }
                });
        server.createContext(
                "/rejected/chat/completions",
                exchange -> {
                    try (exchange) {
                        byte[] error =
                                "raw provider failure with fixture-key"
                                        .getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(401, error.length);
                        exchange.getResponseBody().write(error);
                    }
                });
        server.start();
        try {
            String origin = "http://127.0.0.1:" + server.getAddress().getPort();
            settings("/api/settings/model/test", origin + "/v1", "draft-model", "fixture-key")
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.message")
                    .isNotEmpty();
            assertThat(authorization.get()).isEqualTo("Bearer fixture-key");
            assertThat(body.get())
                    .contains("draft-model", "Reply with OK.", "\"role\":\"user\"")
                    .doesNotContain("tools", "fixture-key");
            settings("/api/settings/model/test", origin + "/redirect", "draft-model", "fixture-key")
                    .expectStatus()
                    .isEqualTo(502)
                    .expectBody()
                    .jsonPath("$.detail")
                    .isNotEmpty();
            assertThat(redirectReceived).hasNullValue();
            settings("/api/settings/model/test", origin + "/rejected", "draft-model", "fixture-key")
                    .expectStatus()
                    .isEqualTo(502)
                    .expectBody(String.class)
                    .value(
                            reply ->
                                    assertThat(reply)
                                            .doesNotContain("raw provider", "fixture-key"));
            client.get()
                    .uri("/api/settings/model")
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.configured")
                    .isEqualTo(false);
            settings("/api/settings/model", origin + "/v1", "saved-model", "reusable-key")
                    .expectStatus()
                    .isOk();
            settings("/api/settings/model/test", origin + "/v1/", "other-draft", null)
                    .expectStatus()
                    .isOk();
            assertThat(authorization.get()).isEqualTo("Bearer reusable-key");
            client.get()
                    .uri("/api/settings/model")
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.model")
                    .isEqualTo("saved-model");
        } finally {
            server.stop(0);
        }
    }

    private WebTestClient settingsClient() {
        return WebTestClient.bindToController(
                        new ModelSettingsController(new ModelConfiguration(jdbc, dataDirectory)))
                .configureClient()
                .responseTimeout(Duration.ofSeconds(10))
                .build();
    }

    private WebTestClient.ResponseSpec settings(String path, String url, String model, String key) {
        var body = new HashMap<String, String>();
        body.put("baseUrl", url);
        body.put("model", model);
        if (key != null) {
            body.put("apiKey", key);
        }
        var request = path.endsWith("/test") ? client.post() : client.put();
        return request.uri(path).bodyValue(body).exchange();
    }
}
