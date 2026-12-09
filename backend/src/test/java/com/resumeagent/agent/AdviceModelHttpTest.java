package com.resumeagent.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.resumeagent.casework.CaseSnapshot.ResumeBlock;
import com.resumeagent.match.MatchOutputException;
import com.resumeagent.match.MatchReport;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.sqlite.SQLiteDataSource;

class AdviceModelHttpTest {
    private static final List<MatchReport.Item> ITEMS =
            List.of(
                    new MatchReport.Item(
                            new MatchReport.Requirement("R1", MatchReport.Kind.CORE, 0, 4, "开发工具"),
                            MatchReport.Status.DIRECT,
                            List.of("page"),
                            "有经验"));
    private static final List<ResumeBlock> BLOCKS =
            List.of(new ResumeBlock("page", "第 1 页", "开发智能体工具。", false));
    private final ObjectMapper json = new ObjectMapper();
    @TempDir Path dataDirectory;

    @Test
    void retriesMalformedAdviceAndToleratesAnAdditionalResponseField() throws Exception {
        var calls = new AtomicInteger();
        var responseFormats = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/v1/chat/completions",
                exchange -> {
                    try (exchange) {
                        var request = json.readTree(exchange.getRequestBody());
                        responseFormats.add(request.path("response_format").path("type").asText());
                        String text =
                                calls.incrementAndGet() == 1
                                        ? "还需要稍作说明"
                                        : """
                        {"summary":"突出工具开发","focus":[],"strengths":[],"actions":[],"extra":"忽略附加字段"}
                        """;
                        var message = Map.of("role", "assistant", "content", text);
                        send(
                                exchange,
                                200,
                                Map.of(
                                        "id",
                                        "fixture",
                                        "object",
                                        "chat.completion",
                                        "created",
                                        1,
                                        "model",
                                        "fixture",
                                        "choices",
                                        List.of(
                                                Map.of(
                                                        "index",
                                                        0,
                                                        "message",
                                                        message,
                                                        "finish_reason",
                                                        "stop"))));
                    }
                });
        server.start();
        try {
            var config = spy(configured(server));
            doReturn(new ModelConfiguration.AdviceTarget(config.externalModelOrNull(), true))
                    .when(config)
                    .adviceTarget();
            var report = new AdviceModel(config, json).diagnose(ITEMS, BLOCKS);
            assertThat(report.summary()).isEqualTo("突出工具开发");
            assertThat(calls).hasValue(2);
            assertThat(responseFormats).containsExactly("json_object", "json_object");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void identifiesProviderThrottlingWithoutRetryingOrEchoingTheProviderBody() throws Exception {
        var calls = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/v1/chat/completions",
                exchange -> {
                    try (exchange) {
                        calls.incrementAndGet();
                        exchange.getRequestBody().readAllBytes();
                        send(
                                exchange,
                                429,
                                Map.of("error", Map.of("message", "fixture vendor body")));
                    }
                });
        server.start();
        try {
            var advisor = new AdviceModel(configured(server), json);
            assertThatThrownBy(() -> advisor.diagnose(ITEMS, BLOCKS))
                    .isInstanceOf(MatchOutputException.class)
                    .hasMessageContaining("限流")
                    .hasMessageNotContaining("fixture vendor body");
            assertThat(calls).hasValue(1);
        } finally {
            server.stop(0);
        }
    }

    private ModelConfiguration configured(HttpServer server) {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + dataDirectory.resolve("settings.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/004-model-settings.sql"))
                .execute(source);
        var config = new ModelConfiguration(new JdbcTemplate(source), dataDirectory);
        config.save(
                new ModelSettingsInput(
                        "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                        "fixture",
                        "fixture-key"));
        return config;
    }

    private void send(HttpExchange exchange, int status, Object response) throws IOException {
        var bytes = json.writeValueAsBytes(response);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
