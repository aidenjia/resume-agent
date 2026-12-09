package com.resumeagent.agent;

import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.transport.HttpTransportConfig;
import io.agentscope.core.model.transport.JdkHttpTransport;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
@DependsOnDatabaseInitialization
final class ModelConfiguration {

    static final String CHAT_COMPLETIONS_PATH = "/chat/completions";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration MODEL_TIMEOUT = Duration.ofSeconds(40);
    private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "[::1]");

    private final JdbcTemplate jdbc;
    private final ModelKeyFile keys;
    private final HttpClient httpClient =
            HttpClient.newBuilder()
                    .connectTimeout(CONNECT_TIMEOUT)
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
    private volatile ActiveSettings active;

    ModelConfiguration(
            JdbcTemplate jdbc, @Value("${resume-agent.data-directory}") Path dataDirectory) {
        this.jdbc = jdbc;
        this.keys = new ModelKeyFile(dataDirectory);
        this.active =
                jdbc
                        .query(
                                "SELECT base_url, model, encrypted_key FROM model_settings WHERE id = 1",
                                (row, index) ->
                                        restore(
                                                row.getString("base_url"),
                                                row.getString("model"),
                                                row.getBytes("encrypted_key")))
                        .stream()
                        .findFirst()
                        .orElseGet(
                                () ->
                                        new ActiveSettings(
                                                new ModelSettingsView(false, "", "", false),
                                                "",
                                                null));
    }

    boolean externalEnabled() {
        return externalModelOrNull() != null;
    }

    Model externalModelOrNull() {
        return active.external();
    }

    AdviceTarget adviceTarget() {
        ActiveSettings saved = active;
        return new AdviceTarget(
                saved.external(),
                saved.external() != null && isDeepSeek(URI.create(saved.view().baseUrl())));
    }

    ModelSettingsView settings() {
        return active.view();
    }

    HttpClient httpClient() {
        return httpClient;
    }

    String deepSeekApiKey() {
        ActiveSettings saved = active;
        return saved.view().configured()
                        && "api.deepseek.com"
                                .equalsIgnoreCase(URI.create(saved.view().baseUrl()).getHost())
                ? saved.apiKey()
                : "";
    }

    synchronized ModelSettingsView save(ModelSettingsInput input) {
        var candidate = validate(input);
        var updated = activate(candidate);
        byte[] ciphertext;
        try {
            ciphertext = keys.encrypt(updated.view().baseUrl(), candidate.apiKey());
        } catch (IOException | GeneralSecurityException failure) {
            throw new ResponseStatusException(
                    HttpStatus.INTERNAL_SERVER_ERROR, "无法保存模型密钥，请检查本地数据目录。");
        }
        jdbc.update(
                """
                INSERT INTO model_settings (id, base_url, model, encrypted_key)
                VALUES (1, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    base_url = excluded.base_url,
                    model = excluded.model,
                    encrypted_key = excluded.encrypted_key
                """,
                updated.view().baseUrl(),
                updated.view().model(),
                ciphertext);
        active = updated;
        return updated.view();
    }

    ModelSettingsInput validate(ModelSettingsInput input) {
        URI endpoint = parseEndpoint(stripped(input.baseUrl()));
        if (endpoint == null) {
            throw invalid("请输入 HTTPS Base URL，或本机的 HTTP Base URL。网址不能包含凭据、查询参数或片段。");
        }
        String modelName = stripped(input.model());
        if (modelName.isEmpty()
                || modelName.length() > 256
                || modelName.chars().anyMatch(Character::isISOControl)) {
            throw invalid("请输入有效的模型名称。");
        }
        String apiKey = stripped(input.apiKey());
        if (input.apiKey() != null && input.apiKey().chars().anyMatch(Character::isISOControl)) {
            throw invalid("请输入有效的 API Key。");
        }
        if (apiKey.isEmpty()) {
            ActiveSettings saved = active;
            if (endpoint.toString().equals(saved.view().baseUrl())) {
                apiKey = saved.apiKey();
            }
        }
        if (apiKey.isEmpty()
                || apiKey.length() > 4096
                || apiKey.chars().anyMatch(character -> character < '!' || character > '~')) {
            throw invalid("请填写这个 Base URL 的 API Key。");
        }
        return new ModelSettingsInput(endpoint.toString(), modelName, apiKey);
    }

    private ActiveSettings restore(String baseUrl, String model, byte[] encryptedKey) {
        try {
            return activate(
                    new ModelSettingsInput(baseUrl, model, keys.decrypt(baseUrl, encryptedKey)));
        } catch (IOException | GeneralSecurityException failure) {
            LoggerFactory.getLogger(ModelConfiguration.class)
                    .warn(
                            "Could not read the stored model credential. Enter an API key in model settings.");
            return new ActiveSettings(
                    new ModelSettingsView(false, baseUrl, model, false), "", null);
        }
    }

    private ActiveSettings activate(ModelSettingsInput input) {
        var view = new ModelSettingsView(true, input.baseUrl(), input.model(), true);
        return new ActiveSettings(
                view,
                input.apiKey(),
                buildExternal(input.apiKey(), URI.create(input.baseUrl()), input.model()));
    }

    private static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static String stripped(String value) {
        return value == null ? "" : value.strip();
    }

    private static URI parseEndpoint(String baseUrl) {
        try {
            URI endpoint = URI.create(baseUrl).normalize();
            if (endpoint.getScheme() == null
                    || endpoint.getHost() == null
                    || endpoint.getUserInfo() != null
                    || endpoint.getQuery() != null
                    || endpoint.getFragment() != null
                    || endpoint.getRawAuthority().endsWith(":")
                    || endpoint.getPort() == 0
                    || endpoint.getPort() > 65535
                    || baseUrl.length() > 2048) {
                return null;
            }
            String host = endpoint.getHost().toLowerCase(Locale.ROOT);
            String scheme = endpoint.getScheme().toLowerCase(Locale.ROOT);
            if (!"https".equals(scheme) && !("http".equals(scheme) && LOOPBACK.contains(host))) {
                return null;
            }
            int port = endpoint.getPort();
            int defaultPort = "https".equals(scheme) ? 443 : 80;
            String authority = port < 0 || port == defaultPort ? host : host + ":" + port;
            String path = endpoint.getRawPath().replaceFirst("/+$", "");
            return URI.create(scheme + "://" + authority + path);
        } catch (IllegalArgumentException invalidEndpoint) {
            return null;
        }
    }

    private Model buildExternal(String apiKey, URI endpoint, String name) {
        var options =
                GenerateOptions.builder()
                        .maxTokens(8_000)
                        .executionConfig(
                                ExecutionConfig.builder()
                                        .timeout(MODEL_TIMEOUT)
                                        .maxAttempts(1)
                                        .build());
        providerOptions(endpoint).forEach(options::additionalBodyParam);
        var transport =
                JdkHttpTransport.builder()
                        .client(httpClient)
                        .config(
                                HttpTransportConfig.builder()
                                        .connectTimeout(CONNECT_TIMEOUT)
                                        .responseTimeout(MODEL_TIMEOUT)
                                        .build())
                        .build();
        return OpenAIChatModel.builder()
                .apiKey(apiKey)
                .baseUrl(endpoint.toString())
                .endpointPath(CHAT_COMPLETIONS_PATH)
                .modelName(name)
                .httpTransport(transport)
                .stream(false)
                .generateOptions(options.build())
                .nativeStructuredOutput(false)
                .nativeStructuredOutputWithTools(false)
                .build();
    }

    static Map<String, Object> providerOptions(URI endpoint) {
        return isDeepSeek(endpoint) ? Map.of("thinking", Map.of("type", "disabled")) : Map.of();
    }

    private static boolean isDeepSeek(URI endpoint) {
        return "api.deepseek.com".equalsIgnoreCase(endpoint.getHost());
    }

    record AdviceTarget(Model model, boolean jsonOutput) {}

    private record ActiveSettings(ModelSettingsView view, String apiKey, Model external) {
        @Override
        public String toString() {
            return view.toString();
        }
    }
}
