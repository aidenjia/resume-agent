package com.resumeagent.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public final class DeepSeekOcrClient {
    private static final Duration TIMEOUT = Duration.ofSeconds(190);
    private static final Pattern BOX = Pattern.compile("(?s)<[|｜]box[|｜]>.*?<[|｜]/box[|｜]>");
    private static final Pattern REF = Pattern.compile("<[|｜]/?ref[|｜]>");

    private final ModelConfiguration models;
    private final ObjectMapper json;
    private final URI endpoint;
    private final String dedicatedKey;

    DeepSeekOcrClient(
            ModelConfiguration models,
            ObjectMapper json,
            @Value("${resume-agent.ocr-endpoint:https://api.deepseek.com/v1/tools/ocr}")
                    URI endpoint,
            @Value("${resume-agent.ocr-api-key}") String dedicatedKey) {
        this.models = models;
        this.json = json;
        this.endpoint = endpoint;
        this.dedicatedKey = dedicatedKey.strip();
    }

    public ParsedResume parse(byte[] bytes, boolean pdf) {
        String apiKey = dedicatedKey.isEmpty() ? models.deepSeekApiKey() : dedicatedKey;
        if (apiKey.isEmpty()) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "请先保存官方 DeepSeek 的模型设置，或配置独立 OCR 密钥，再上传简历。");
        }

        String boundary = "resume-agent-" + UUID.randomUUID();
        String prefix =
                """
                --%1$s
                Content-Disposition: form-data; name="purpose"

                text_recognition
                --%1$s
                Content-Disposition: form-data; name="file"; filename="resume.%2$s"
                Content-Type: %3$s

                """
                        .formatted(
                                boundary,
                                pdf ? "pdf" : "docx",
                                pdf
                                        ? "application/pdf"
                                        : "application/vnd.openxmlformats-officedocument.wordprocessingml.document")
                        .replace("\n", "\r\n");
        HttpRequest request =
                HttpRequest.newBuilder(endpoint)
                        .header("Authorization", "Bearer " + apiKey)
                        .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                        .POST(
                                BodyPublishers.concat(
                                        BodyPublishers.ofString(prefix),
                                        BodyPublishers.ofByteArray(bytes),
                                        BodyPublishers.ofString("\r\n--" + boundary + "--\r\n")))
                        .build();
        var pending = models.httpClient().sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            var response = pending.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            if (response.statusCode() != 200) {
                throw upstreamError(response.statusCode());
            }
            return readPages(json.readTree(response.body()));
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw upstreamError(503);
        } catch (TimeoutException failure) {
            throw upstreamError(504);
        } catch (IOException | ExecutionException failure) {
            throw upstreamError(502);
        } finally {
            pending.cancel(true);
        }
    }

    private static ParsedResume readPages(JsonNode root) {
        if (root == null
                || root.hasNonNull("error")
                || !"ocr.result".equals(root.path("object").asText())) {
            throw upstreamError(502);
        }
        JsonNode pages = root.path("pages");
        if (!pages.isArray() || root.path("page_count").asInt(-1) != pages.size()) {
            throw upstreamError(502);
        }
        var blocks = new ArrayList<Page>();
        var warnings = new ArrayList<String>();
        for (int index = 0; index < pages.size(); index++) {
            JsonNode page = pages.get(index);
            JsonNode text = page.path("text");
            String finishReason = page.path("finish_reason").asText();
            if (!page.path("index").isIntegralNumber()
                    || page.path("index").asInt(-1) != index
                    || !text.isTextual()
                    || !("stop".equals(finishReason) || "length".equals(finishReason))) {
                throw upstreamError(502);
            }
            int number = index + 1;
            if ("length".equals(finishReason)) {
                warnings.add("第 %d 页的识别结果不完整。".formatted(number));
            }
            String cleaned =
                    REF.matcher(BOX.matcher(text.textValue()).replaceAll(""))
                            .replaceAll("")
                            .strip();
            if (!cleaned.isEmpty()) {
                blocks.add(new Page(number, cleaned));
            }
        }
        if (blocks.isEmpty()) {
            throw new ResponseStatusException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "没有识别到简历文字，请检查文件后重试。");
        }
        return new ParsedResume(List.copyOf(blocks), List.copyOf(warnings));
    }

    private static ResponseStatusException upstreamError(int status) {
        return switch (status) {
            case 400, 413 ->
                    new ResponseStatusException(
                            HttpStatus.BAD_REQUEST, "DeepSeek 无法解析此文件，请检查文档格式或密码保护。");
            case 401, 403 ->
                    new ResponseStatusException(
                            HttpStatus.BAD_GATEWAY, "DeepSeek OCR 鉴权失败，请检查 OCR 密钥。");
            case 402 ->
                    new ResponseStatusException(
                            HttpStatus.BAD_GATEWAY, "DeepSeek OCR 账户余额不足，请检查账户后重试。");
            case 429, 503 ->
                    new ResponseStatusException(
                            HttpStatus.SERVICE_UNAVAILABLE, "DeepSeek OCR 暂时繁忙，请稍后重试。");
            case 408, 504 ->
                    new ResponseStatusException(
                            HttpStatus.GATEWAY_TIMEOUT, "DeepSeek OCR 解析超时，请稍后重试。");
            default ->
                    new ResponseStatusException(HttpStatus.BAD_GATEWAY, "DeepSeek OCR 解析失败，请稍后重试。");
        };
    }

    public record Page(int number, String text) {}

    public record ParsedResume(List<Page> pages, List<String> coverageWarnings) {}
}
