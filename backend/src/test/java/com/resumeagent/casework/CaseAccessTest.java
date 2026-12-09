package com.resumeagent.casework;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.resumeagent.agent.AdviceModel;
import com.resumeagent.agent.ConversationModel;
import com.resumeagent.agent.EvidenceMatchEngine;
import com.resumeagent.agent.MatchEngineEvent;
import com.resumeagent.match.AdviceReport;
import com.resumeagent.match.JobRequirementExtractor;
import com.resumeagent.match.MatchOutputException;
import com.resumeagent.match.MatchReport;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.BodyInserters;
import org.sqlite.SQLiteDataSource;
import reactor.core.publisher.Flux;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CaseAccessTest {

    private static final String UNREGISTERED_ORIGINAL = "84d69d34-6e46-41eb-8473-46638f35601f.docx";
    private static final String INCOMPLETE_UPLOAD = "upload-4935122867162.tmp";
    private static final String UNRELATED_FILE = "keep.txt";
    private static final String LEGACY_CASE = "93ce0997-cd82-473d-9287-868268fb3079";

    @TempDir static Path dataDirectory;
    private static HttpServer ocrServer;
    private static final AtomicReference<String> OCR_REQUEST = new AtomicReference<>();
    private static final AtomicReference<String> OCR_AUTH = new AtomicReference<>();
    private static final AtomicBoolean OCR_FAILURE = new AtomicBoolean();

    @LocalServerPort private int serverPort;
    private WebTestClient client;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @MockitoSpyBean private EvidenceMatchEngine engine;
    @MockitoSpyBean private AdviceModel adviceModel;
    @MockitoSpyBean private ConversationModel conversationModel;

    @BeforeEach
    void connectToLocalServer() {
        client = WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + serverPort).build();
    }

    @DynamicPropertySource
    static void configureDataDirectory(DynamicPropertyRegistry registry) throws IOException {
        Path artifacts = Files.createDirectories(dataDirectory.resolve("artifacts"));
        Files.createFile(artifacts.resolve(UNREGISTERED_ORIGINAL));
        Files.createFile(artifacts.resolve(INCOMPLETE_UPLOAD));
        Files.createFile(artifacts.resolve(UNRELATED_FILE));
        Path app = Files.createDirectories(dataDirectory.resolve("app"));
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + app.resolve("workbench.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/001-init.sql")).execute(source);
        new JdbcTemplate(source)
                .update(
                        "INSERT INTO workbench_cases (id, owner_id, updated_at) VALUES (?, ?, ?)",
                        LEGACY_CASE,
                        "former-local-username",
                        0);
        registry.add("resume-agent.data-directory", () -> dataDirectory.toString());
        ocrServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ocrServer.createContext(
                "/v1/tools/ocr",
                exchange -> {
                    try (exchange) {
                        OCR_AUTH.set(exchange.getRequestHeaders().getFirst("Authorization"));
                        OCR_REQUEST.set(
                                new String(
                                        exchange.getRequestBody().readAllBytes(),
                                        StandardCharsets.ISO_8859_1));
                        String response =
                                OCR_FAILURE.get()
                                        ? "{\"error\":{\"type\":\"timeout\"}}"
                                        : """
                                  {"object":"ocr.result","page_count":2,"pages":[
                                    {"index":0,"text":"<｜ref｜>开发 Agent 工具<｜/ref｜><｜box｜>[[1,2,3,4]]<｜/box｜>","finish_reason":"stop"},
                                    {"index":1,"text":"证据检索","finish_reason":"stop"}
                                  ]}
                                  """;
                        byte[] bytes = ("\n\n" + response).getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200, bytes.length);
                        exchange.getResponseBody().write(bytes);
                    }
                });
        ocrServer.start();
        registry.add(
                "resume-agent.ocr-endpoint",
                () -> "http://127.0.0.1:" + ocrServer.getAddress().getPort() + "/v1/tools/ocr");
        registry.add("resume-agent.ocr-api-key", () -> "ocr-fixture-key");
    }

    @AfterAll
    static void stopOcrServer() {
        ocrServer.stop(0);
    }

    @Test
    void opensAnEmptyConversationAndRejectsBlankMessages() {
        String session = localSession();
        String caseId = createCase(session);
        String path = "/api/cases/" + caseId + "/conversation";
        client.get().uri(path).exchange().expectStatus().isOk().expectBody().json("[]");

        var csrf = csrf(session);
        client.post()
                .uri(path)
                .cookie("SESSION", session)
                .header(csrf.headerName(), csrf.token())
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("id", "f4ef24cd-806f-4b94-81c9-d26dd4c8df66", "text", " "))
                .exchange()
                .expectStatus()
                .isBadRequest();
        client.get().uri(path).exchange().expectStatus().isOk().expectBody().json("[]");
    }

    @Test
    void restoresConversationSeparatelyAndReusesAnExistingReplyOnRetry() {
        String session = localSession();
        String caseId = createCase(session);
        String anotherCase = createCase(session);
        String firstId = "30f9a8c0-f9c0-4e2f-bce1-c433259dcedd";
        String secondId = "6793c01d-03b3-4945-8e09-f5d8cd51a0dc";
        String question = "如何写清接口开发经验？";
        String answer = "先说明你负责的接口和上线后的结果。";
        String followUp = "可以举个例子吗？";
        var firstTurn = new ConversationModel.Exchange(question, answer);
        doReturn(answer).when(conversationModel).reply("", List.of(), List.of(), question);
        doReturn("例如，描述你负责的订单接口以及验证方法。")
                .when(conversationModel)
                .reply("", List.of(), List.of(firstTurn), followUp);

        sendMessage(session, caseId, firstId, question)
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.answer")
                .isEqualTo(answer);
        sendMessage(session, caseId, firstId, question).expectStatus().isOk();
        sendMessage(session, caseId, firstId, "不同的问题")
                .expectStatus()
                .isEqualTo(HttpStatus.CONFLICT);
        sendMessage(session, caseId, secondId, followUp).expectStatus().isOk();
        verify(conversationModel, times(1)).reply("", List.of(), List.of(), question);
        verify(conversationModel, times(1)).reply("", List.of(), List.of(firstTurn), followUp);

        client.get()
                .uri("/api/cases/{id}/conversation", caseId)
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$[0].question")
                .isEqualTo(question)
                .jsonPath("$[1].question")
                .isEqualTo(followUp);
        client.get()
                .uri("/api/cases/{id}/conversation", anotherCase)
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .json("[]");
        client.get()
                .uri("/api/cases/{id}", caseId)
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.title")
                .isEqualTo(question);
    }

    private WebTestClient.ResponseSpec sendMessage(
            String session, String caseId, String id, String text) {
        var csrf = csrf(session);
        return client.post()
                .uri("/api/cases/{id}/conversation", caseId)
                .cookie("SESSION", session)
                .header(csrf.headerName(), csrf.token())
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("id", id, "text", text))
                .exchange();
    }

    @Test
    void cleansOnlyInterruptedUploadArtifactsAtStartup() {
        Path artifacts = dataDirectory.resolve("artifacts");
        assertThat(artifacts.resolve(UNREGISTERED_ORIGINAL)).doesNotExist();
        assertThat(artifacts.resolve(INCOMPLETE_UPLOAD)).doesNotExist();
        assertThat(artifacts.resolve(UNRELATED_FILE)).isRegularFile();
    }

    @Test
    void keepsOtherOwnersCasesInvisible() {
        String id = "62fdc9e5-7858-47f7-a681-a0ff34dd27e3";
        jdbc.update(
                "INSERT INTO workbench_cases (id, owner_id, updated_at) VALUES (?, ?, ?)",
                id,
                "another-owner",
                System.currentTimeMillis());
        String session = localSession();
        client.get()
                .uri("/api/cases/{id}", id)
                .cookie("SESSION", session)
                .exchange()
                .expectStatus()
                .isNotFound();
        saveJob(session, id, Map.of("text", "岗位描述")).expectStatus().isNotFound();
    }

    @Test
    void opensLocalWorkspaceWithoutLoginAndProtectsWrites() {
        client.get().uri("/api/cases").exchange().expectStatus().isOk();
        client.get()
                .uri("/api/cases/{id}", LEGACY_CASE)
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.id")
                .isEqualTo(LEGACY_CASE);
        client.post().uri("/api/cases").exchange().expectStatus().isForbidden();
        client.put()
                .uri("/api/settings/model")
                .bodyValue(Map.of("baseUrl", "https://example.test/v1", "model", "fixture"))
                .exchange()
                .expectStatus()
                .isForbidden();
        client.get().uri("/api/session").exchange().expectStatus().isNotFound();
        client.get()
                .uri("/api/settings/model")
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.configured")
                .isEqualTo(false);
    }

    @Test
    void rejectsNonLocalApiHostEvenOnLoopback() {
        client.get()
                .uri("/api/health")
                .header("Host", "not-the-local-workbench.example")
                .exchange()
                .expectStatus()
                .isForbidden();
    }

    @Test
    void preservesUploadedDocumentAndLocatableEvidenceWithSavedJob() throws Exception {
        String session = localSession();
        String caseId = createCase(session);
        byte[] document = docx();

        JsonNode resume =
                upload(session, caseId, "候选人.docx", document)
                        .expectStatus()
                        .isCreated()
                        .expectBody(JsonNode.class)
                        .returnResult()
                        .getResponseBody();
        String versionId = resume.path("id").asText();
        assertThat(resume.path("fileName").asText()).isEqualTo("候选人.docx");
        assertThat(resume.path("sha256").asText())
                .isEqualTo(
                        HexFormat.of()
                                .formatHex(MessageDigest.getInstance("SHA-256").digest(document)));

        String jd = "岗位职责\n  开发 Agent 工具与证据检索。";
        saveJob(session, caseId, Map.of("text", jd, "sourceUrl", "https://example.org/jobs/1"))
                .expectStatus()
                .isOk();

        client.get()
                .uri("/api/cases/{id}", caseId)
                .cookie("SESSION", session)
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.resume.id")
                .isEqualTo(versionId)
                .jsonPath("$.job.text")
                .isEqualTo(jd)
                .jsonPath("$.job.sourceUrl")
                .isEqualTo("https://example.org/jobs/1");
        client.get()
                .uri("/api/cases")
                .cookie("SESSION", session)
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$[0].id")
                .isEqualTo(caseId);

        JsonNode firstRead = blocks(session, caseId, versionId);
        assertThat(firstRead.size()).isEqualTo(2);
        assertThat(firstRead.get(0).path("text").asText()).isEqualTo("开发 Agent 工具");
        assertThat(firstRead.get(1).path("text").asText()).isEqualTo("证据检索");
        assertThat(firstRead.get(0).path("location").asText()).isEqualTo("第 1 页");
        assertThat(OCR_AUTH.get()).isEqualTo("Bearer ocr-fixture-key");
        assertThat(OCR_REQUEST.get())
                .contains("name=\"purpose\"", "text_recognition", "filename=\"resume.docx\"")
                .contains(new String(document, StandardCharsets.ISO_8859_1));
        assertThat(firstRead.get(0).path("id").asText())
                .isNotBlank()
                .isNotEqualTo(firstRead.get(1).path("id").asText());
        assertThat(blocks(session, caseId, versionId)).isEqualTo(firstRead);
        assertThat(dataDirectory.resolve("artifacts").resolve(versionId + ".docx"))
                .hasBinaryContent(document);
        client.get()
                .uri("/api/cases/{id}/resumes/{versionId}/file", caseId, versionId)
                .exchange()
                .expectStatus()
                .isOk()
                .expectHeader()
                .valueMatches("Content-Disposition", "attachment.*")
                .expectBody(byte[].class)
                .isEqualTo(document);

        String secondCaseId = createCase(session);
        client.get()
                .uri("/api/cases/{id}/resumes/{versionId}/blocks", secondCaseId, versionId)
                .cookie("SESSION", session)
                .exchange()
                .expectStatus()
                .isNotFound();
    }

    @Test
    void uploadsPdfAndKeepsThePreviousVersionWhenParsingFails() throws Exception {
        String session = localSession();
        String caseId = createCase(session);
        byte[] pdf = "%PDF-1.7\nsynthetic OCR upload".getBytes(StandardCharsets.UTF_8);
        JsonNode resume =
                upload(session, caseId, "候选人.PDF", pdf)
                        .expectStatus()
                        .isCreated()
                        .expectBody(JsonNode.class)
                        .returnResult()
                        .getResponseBody();
        String versionId = resume.path("id").asText();
        assertThat(OCR_REQUEST.get()).contains("filename=\"resume.pdf\"", "%PDF-1.7");
        assertThat(dataDirectory.resolve("artifacts").resolve(versionId + ".pdf"))
                .hasBinaryContent(pdf);
        String preview = "/api/cases/{id}/resumes/{versionId}/preview";
        client.get()
                .uri(preview, caseId, versionId)
                .exchange()
                .expectStatus()
                .isOk()
                .expectHeader()
                .contentType(MediaType.APPLICATION_PDF)
                .expectHeader()
                .valueMatches("Content-Disposition", "inline.*")
                .expectBody(byte[].class)
                .isEqualTo(pdf);
        client.get()
                .uri(preview, createCase(session), versionId)
                .exchange()
                .expectStatus()
                .isNotFound();

        OCR_FAILURE.set(true);
        try {
            upload(session, caseId, "重试.pdf", pdf).expectStatus().isEqualTo(HttpStatus.BAD_GATEWAY);
        } finally {
            OCR_FAILURE.set(false);
        }
        client.get()
                .uri("/api/cases/{id}", caseId)
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.resume.id")
                .isEqualTo(versionId);
        assertThat(blocks(session, caseId, versionId).get(1).path("location").asText())
                .isEqualTo("第 2 页");
        upload(session, caseId, "重试.pdf", pdf).expectStatus().isCreated();
    }

    @Test
    void requiresExternalConfigurationForEveryNewAnalysis() throws Exception {
        String session = localSession();
        String caseId = createCase(session);

        client.get()
                .uri("/api/cases/{id}/analysis-settings", caseId)
                .cookie("SESSION", session)
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.externalEnabled")
                .isEqualTo(false);

        String resumeId =
                upload(session, caseId, "候选人.docx", docx())
                        .expectStatus()
                        .isCreated()
                        .expectBody(JsonNode.class)
                        .returnResult()
                        .getResponseBody()
                        .path("id")
                        .asText();
        String jobId =
                saveJob(session, caseId, Map.of("text", "开发 Agent 工具。"))
                        .expectStatus()
                        .isOk()
                        .expectBody(JsonNode.class)
                        .returnResult()
                        .getResponseBody()
                        .path("id")
                        .asText();
        Csrf token = csrf(session);
        client.post()
                .uri("/api/cases/{id}/analyses", caseId)
                .cookie("SESSION", session)
                .header(token.headerName(), token.token())
                .bodyValue(
                        Map.of(
                                "resumeVersionId",
                                resumeId,
                                "jobSnapshotId",
                                jobId,
                                "mode",
                                "EXTERNAL"))
                .exchange()
                .expectStatus()
                .isEqualTo(HttpStatus.CONFLICT)
                .expectBody()
                .jsonPath("$.detail")
                .isEqualTo("请先在页面的模型设置中保存 Base URL、模型名称和 API 密钥。");

        startAnalysis(session, caseId, resumeId, jobId)
                .expectStatus()
                .isEqualTo(HttpStatus.CONFLICT)
                .expectBody()
                .jsonPath("$.detail")
                .isEqualTo("请先在页面的模型设置中保存 Base URL、模型名称和 API 密钥。");
        client.post()
                .uri("/api/cases/{id}/analyses", caseId)
                .cookie("SESSION", session)
                .header(token.headerName(), token.token())
                .bodyValue(
                        Map.of(
                                "resumeVersionId",
                                resumeId,
                                "jobSnapshotId",
                                jobId,
                                "mode",
                                "OFFLINE"))
                .exchange()
                .expectStatus()
                .isBadRequest();
        client.get()
                .uri("/api/cases/{id}/analyses", caseId)
                .cookie("SESSION", session)
                .exchange()
                .expectStatus()
                .isNoContent();
        jdbc.update(
                """
                INSERT INTO match_runs (id, case_id, resume_version_id, job_snapshot_id, status, report_json)
                VALUES (?, ?, ?, ?, 'COMPLETED', '{"items":[]}')
                """,
                java.util.UUID.randomUUID().toString(),
                caseId,
                resumeId,
                jobId);
        client.get()
                .uri("/api/cases/{id}/analyses", caseId)
                .cookie("SESSION", session)
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.mode")
                .isEqualTo("OFFLINE")
                .jsonPath("$.status")
                .isEqualTo("COMPLETED")
                .jsonPath("$.report.items")
                .isArray();
    }

    @Test
    void retiresTheSampleAnalysisEndpointAndKeepsHealthAvailable() {
        Csrf token = csrf(null);
        client.post()
                .uri("/api/job-analysis/runs")
                .cookie("SESSION", token.sessionId())
                .header(token.headerName(), token.token())
                .exchange()
                .expectStatus()
                .isNotFound();
        client.get()
                .uri("/api/health")
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.status")
                .isEqualTo("UP");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void matchesSavedMaterialsAndReplaysThePersistedToolEvents(boolean missingRewrite)
            throws Exception {
        doReturn(true).when(engine).externalEnabled();
        String session = localSession();
        String caseId = createCase(session);
        String resumeId =
                upload(session, caseId, "候选人.docx", docx())
                        .expectStatus()
                        .isCreated()
                        .expectBody(JsonNode.class)
                        .returnResult()
                        .getResponseBody()
                        .path("id")
                        .asText();
        String jd = "核心职责：开发 Agent 工具。\n硬性要求：三年以上 Go 开发经验。";
        String jobId =
                saveJob(session, caseId, Map.of("text", jd))
                        .expectStatus()
                        .isOk()
                        .expectBody(JsonNode.class)
                        .returnResult()
                        .getResponseBody()
                        .path("id")
                        .asText();
        var requirements = JobRequirementExtractor.extract(jd);
        String evidence = blocks(session, caseId, resumeId).get(0).path("id").asText();
        var report =
                new MatchReport(
                        List.of(
                                new MatchReport.Item(
                                        requirements.get(0),
                                        MatchReport.Status.DIRECT,
                                        List.of(evidence),
                                        "简历中有工具开发经历。"),
                                new MatchReport.Item(
                                        requirements.get(1),
                                        MatchReport.Status.UNKNOWN,
                                        List.of(),
                                        "请确认 Go 项目经历。")));
        doReturn(
                        Flux.just(
                                new MatchEngineEvent.ToolStarted("load_skill_through_path"),
                                new MatchEngineEvent.ToolCompleted("load_skill_through_path"),
                                new MatchEngineEvent.ToolCompleted("list_job_requirements"),
                                new MatchEngineEvent.ToolCompleted("read_resume_blocks"),
                                new MatchEngineEvent.Finished(report)))
                .when(engine)
                .match(anyString(), anyString(), any(), anyList());

        client.get()
                .uri("/api/cases/{id}/analyses", caseId)
                .cookie("SESSION", session)
                .exchange()
                .expectStatus()
                .isNoContent();
        JsonNode started =
                startAnalysis(session, caseId, resumeId, jobId)
                        .expectStatus()
                        .isAccepted()
                        .expectBody(JsonNode.class)
                        .returnResult()
                        .getResponseBody();

        String runId = started.path("runId").asText();
        assertThat(started.path("mode").asText()).isEqualTo("EXTERNAL");
        List<ServerSentEvent<JsonNode>> events = analysisEvents(session, caseId, runId, null);
        assertThat(events)
                .extracting(ServerSentEvent::event)
                .contains("tool.started", "tool.completed");
        assertThat(events.getFirst().event()).isEqualTo("run.started");
        assertThat(events.getLast().event()).isEqualTo("run.completed");
        client.get()
                .uri("/api/cases/{id}/runs/{runId}/advice", caseId, runId)
                .cookie("SESSION", session)
                .exchange()
                .expectStatus()
                .isNoContent();
        assertThat(events.stream().map(event -> event.data().path("toolName").asText()).toList())
                .contains("load_skill_through_path", "list_job_requirements", "read_resume_blocks");
        assertThat(analysisEvents(session, caseId, runId, events.getFirst().id()))
                .isEqualTo(events.subList(1, events.size()));

        JsonNode completed =
                client.get()
                        .uri("/api/cases/{id}/runs/{runId}", caseId, runId)
                        .cookie("SESSION", session)
                        .exchange()
                        .expectStatus()
                        .isOk()
                        .expectBody(JsonNode.class)
                        .returnResult()
                        .getResponseBody();
        assertThat(completed.path("status").asText()).isEqualTo("COMPLETED");
        JsonNode items = completed.path("report").path("items");
        assertThat(items.size()).isEqualTo(2);
        assertThat(items.get(0).path("status").asText()).isEqualTo("DIRECT");
        assertThat(items.get(1).path("status").asText()).isEqualTo("UNKNOWN");
        assertThat(items.get(0).path("evidenceIds").get(0).asText())
                .isEqualTo(blocks(session, caseId, resumeId).get(0).path("id").asText());
        for (JsonNode item : items) {
            JsonNode requirement = item.path("requirement");
            int start = requirement.path("start").intValue();
            int end = requirement.path("end").intValue();
            assertThat(jd.substring(start, end)).isEqualTo(requirement.path("text").asText());
        }
        verifyProfessionalAdvice(session, caseId, runId, evidence, missingRewrite);

        client.get()
                .uri("/api/cases/{id}/analyses", caseId)
                .cookie("SESSION", session)
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.runId")
                .isEqualTo(runId);
        String anotherCase = createCase(session);
        client.get()
                .uri("/api/cases/{id}/runs/{runId}", anotherCase, runId)
                .cookie("SESSION", session)
                .exchange()
                .expectStatus()
                .isNotFound();
        saveJob(session, caseId, Map.of("text", "替换的岗位。")).expectStatus().isOk();
        saveReview(
                        session,
                        caseId,
                        runId,
                        "R2",
                        "CONFIRM",
                        Map.of(
                                "decision",
                                "ACCEPTED",
                                "text",
                                "过期报告的改写",
                                "adviceRevision",
                                2,
                                "reviewVersion",
                                1))
                .expectStatus()
                .isEqualTo(HttpStatus.CONFLICT);
        Csrf adviceToken = csrf(session);
        client.post()
                .uri("/api/cases/{id}/runs/{runId}/advice", caseId, runId)
                .cookie("SESSION", session)
                .header(adviceToken.headerName(), adviceToken.token())
                .exchange()
                .expectStatus()
                .isEqualTo(HttpStatus.CONFLICT);
        client.get()
                .uri("/api/cases/{id}/analyses", caseId)
                .cookie("SESSION", session)
                .exchange()
                .expectStatus()
                .isNoContent();
        startAnalysis(session, caseId, resumeId, jobId)
                .expectStatus()
                .isEqualTo(HttpStatus.CONFLICT);
    }

    private void verifyProfessionalAdvice(
            String session, String caseId, String runId, String evidence, boolean missingRewrite)
            throws IOException {
        var source = new AdviceReport.Source(evidence, "开发 Agent 工具");
        var proposal =
                new AdviceReport(
                        "工具开发有证据，优先确认 Go 经历。",
                        List.of(new AdviceReport.Focus("R1", "岗位需要工具开发经验。")),
                        List.of(
                                new AdviceReport.Strength(
                                        "R1", "工具开发", "与岗位职责对应。", "项目经历前两条", source)),
                        List.of(
                                new AdviceReport.Action(
                                        "R1",
                                        AdviceReport.ActionKind.REWRITE,
                                        "突出工具开发",
                                        "项目经历",
                                        "明确核心职责。",
                                        source,
                                        "主导开发 Agent 工具。",
                                        null,
                                        null),
                                new AdviceReport.Action(
                                        "R2",
                                        AdviceReport.ActionKind.CONFIRM,
                                        "补充 Go 经历",
                                        "工作经历",
                                        "岗位明确要求 Go 年限。",
                                        null,
                                        null,
                                        "你有几年 Go 开发经验？",
                                        null)));
        if (missingRewrite) {
            proposal =
                    new AdviceReport(
                            proposal.summary(),
                            proposal.focus(),
                            proposal.strengths(),
                            List.of(proposal.actions().getLast()));
        }
        doThrow(new MatchOutputException("建议暂不可用。"))
                .doReturn(proposal)
                .when(adviceModel)
                .diagnose(anyList(), anyList());
        doReturn("面向智能体场景开发 Agent 工具。").when(adviceModel).rewrite(anyString(), anyString());
        doReturn(
                        new AdviceModel.Assessment(
                                MatchReport.Status.DIRECT,
                                "有三年 Go 开发经验",
                                "已补足岗位要求的 Go 年限。",
                                "有三年 Go 开发经验。"))
                .when(adviceModel)
                .reassess(any(), any(), anyString(), anyString());

        String url = "/api/cases/{id}/runs/{runId}/advice";
        Csrf first = csrf(session);
        client.post()
                .uri(url, caseId, runId)
                .cookie("SESSION", session)
                .header(first.headerName(), first.token())
                .exchange()
                .expectStatus()
                .isEqualTo(HttpStatus.BAD_GATEWAY);
        client.get()
                .uri("/api/cases/{id}/runs/{runId}", caseId, runId)
                .cookie("SESSION", session)
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.status")
                .isEqualTo("COMPLETED");
        Csrf second = csrf(session);
        client.post()
                .uri(url, caseId, runId)
                .cookie("SESSION", session)
                .header(second.headerName(), second.token())
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.revision")
                .isEqualTo(1)
                .jsonPath("$.report.actions[0].requirementId")
                .isEqualTo("R2")
                .jsonPath("$.report.actions[1].draft")
                .isEqualTo("面向智能体场景开发 Agent 工具。");

        saveLongTermFact(session, caseId, runId, 1).expectStatus().isEqualTo(HttpStatus.CONFLICT);
        for (int attempt = 0; attempt < 2; attempt++) {
            Csrf token = csrf(session);
            client.put()
                    .uri(url + "/R2", caseId, runId)
                    .cookie("SESSION", session)
                    .header(token.headerName(), token.token())
                    .bodyValue(Map.of("fact", "有三年 Go 开发经验", "revision", 1))
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.revision")
                    .isEqualTo(2)
                    .jsonPath("$.report.actions[0].resolution.status")
                    .isEqualTo("DIRECT")
                    .jsonPath("$.report.actions[0].resolution.draft")
                    .isEqualTo("有三年 Go 开发经验。")
                    .jsonPath("$.report.actions[1].draft")
                    .isEqualTo("面向智能体场景开发 Agent 工具。");
        }
        client.get()
                .uri(url, caseId, runId)
                .cookie("SESSION", session)
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.report.actions[0].resolution.fact")
                .isEqualTo("有三年 Go 开发经验");
        verifyLongTermFact(session, caseId, runId);
        verifyRewriteReview(session, caseId, runId);
    }

    private WebTestClient.ResponseSpec saveLongTermFact(
            String session, String caseId, String runId, int revision) {
        var token = csrf(session);
        return client.post()
                .uri("/api/memory/facts")
                .cookie("SESSION", session)
                .header(token.headerName(), token.token())
                .bodyValue(
                        Map.of(
                                "caseId",
                                caseId,
                                "runId",
                                runId,
                                "requirementId",
                                "R2",
                                "adviceRevision",
                                revision))
                .exchange();
    }

    private void verifyLongTermFact(String session, String caseId, String runId)
            throws IOException {
        String base = "/api/memory/facts";
        client.get()
                .uri(base)
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$[?(@.source.runId == '" + runId + "')]")
                .isEmpty();
        saveLongTermFact(session, caseId, runId, 1).expectStatus().isEqualTo(HttpStatus.CONFLICT);
        var saved =
                saveLongTermFact(session, caseId, runId, 2)
                        .expectStatus()
                        .isOk()
                        .expectBody(JsonNode.class)
                        .returnResult()
                        .getResponseBody();
        assertThat(saved.path("text").asText()).isEqualTo("有三年 Go 开发经验");
        assertThat(saved.path("source").path("caseId").asText()).isEqualTo(caseId);
        String id = saved.path("id").asText();
        saveLongTermFact(session, caseId, runId, 2)
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.id")
                .isEqualTo(id);

        // Both runs reference a fact from conversation A, but belong to a different conversation.
        String nextCase = createCase(session);
        String nextResume =
                upload(session, nextCase, "第二份样例.docx", docx())
                        .expectStatus()
                        .isCreated()
                        .expectBody(JsonNode.class)
                        .returnResult()
                        .getResponseBody()
                        .path("id")
                        .asText();
        String nextJd = "需要三年 Go 开发经验";
        String nextJob =
                saveJob(session, nextCase, Map.of("text", nextJd))
                        .expectStatus()
                        .isOk()
                        .expectBody(JsonNode.class)
                        .returnResult()
                        .getResponseBody()
                        .path("id")
                        .asText();
        String evidenceId = "fact:" + id + ":1";
        var requirement = JobRequirementExtractor.extract(nextJd).getFirst();
        var remembered =
                new MatchReport(
                        List.of(
                                new MatchReport.Item(
                                        requirement,
                                        MatchReport.Status.DIRECT,
                                        List.of(evidenceId),
                                        "来自已确认事实。")));
        String currentRun = fixtureRun(nextCase, nextResume, nextJob, remembered);
        String staleRun = fixtureRun(nextCase, nextResume, nextJob, remembered);
        doReturn(
                        new AdviceReport(
                                "此前已确认相关经验。",
                                List.of(new AdviceReport.Focus(requirement.id(), "岗位关注 Go 经验。")),
                                List.of(
                                        new AdviceReport.Strength(
                                                requirement.id(),
                                                "Go 经验",
                                                "此前已确认。",
                                                "工作经历",
                                                new AdviceReport.Source(
                                                        evidenceId, "有三年 Go 开发经验"))),
                                List.of()))
                .when(adviceModel)
                .diagnose(anyList(), anyList());
        generateAdvice(session, nextCase, currentRun)
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.report.strengths[0].source.blockId")
                .isEqualTo(evidenceId);

        var editToken = csrf(session);
        client.patch()
                .uri(base + "/{id}", id)
                .cookie("SESSION", session)
                .header(editToken.headerName(), editToken.token())
                .bodyValue(Map.of("text", "有两年 Go 开发经验", "version", 1))
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.version")
                .isEqualTo(2)
                .jsonPath("$.sourceText")
                .isEqualTo("有三年 Go 开发经验")
                .jsonPath("$.text")
                .isEqualTo("有两年 Go 开发经验");
        generateAdvice(session, nextCase, staleRun).expectStatus().isEqualTo(HttpStatus.CONFLICT);

        var revokeToken = csrf(session);
        client.delete()
                .uri(base + "/{id}?version=2", id)
                .cookie("SESSION", session)
                .header(revokeToken.headerName(), revokeToken.token())
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.revoked")
                .isEqualTo(true);
        saveLongTermFact(session, caseId, runId, 2)
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.revoked")
                .isEqualTo(true);
    }

    private String fixtureRun(String caseId, String resumeId, String jobId, MatchReport report) {
        String id = java.util.UUID.randomUUID().toString();
        jdbc.update(
                "INSERT INTO match_runs (id, case_id, resume_version_id, job_snapshot_id, status, report_json) VALUES (?, ?, ?, ?, 'COMPLETED', ?)",
                id,
                caseId,
                resumeId,
                jobId,
                json.valueToTree(report).toString());
        jdbc.update("INSERT INTO match_run_modes VALUES (?, 'EXTERNAL')", id);
        return id;
    }

    private WebTestClient.ResponseSpec generateAdvice(String session, String caseId, String runId) {
        var token = csrf(session);
        return client.post()
                .uri("/api/cases/{id}/runs/{runId}/advice", caseId, runId)
                .cookie("SESSION", session)
                .header(token.headerName(), token.token())
                .exchange();
    }

    @Test
    void exportsOnlyAcceptedCurrentEditsAndReplaysTheSameWordVersion() throws Exception {
        String session = localSession();
        String caseId = createCase(session);
        byte[] original = docx();
        String resumeId =
                upload(session, caseId, "测试简历.docx", original)
                        .expectStatus()
                        .isCreated()
                        .expectBody(JsonNode.class)
                        .returnResult()
                        .getResponseBody()
                        .path("id")
                        .asText();
        String jobId =
                saveJob(session, caseId, Map.of("text", "开发 Agent 工具。\n证据检索。\n协作。\n文档。"))
                        .expectStatus()
                        .isOk()
                        .expectBody(JsonNode.class)
                        .returnResult()
                        .getResponseBody()
                        .path("id")
                        .asText();
        var evidence = blocks(session, caseId, resumeId);
        String runId = java.util.UUID.randomUUID().toString();
        jdbc.update(
                "INSERT INTO match_runs (id, case_id, resume_version_id, job_snapshot_id, status, report_json) VALUES (?, ?, ?, ?, 'COMPLETED', ?)",
                runId,
                caseId,
                resumeId,
                jobId,
                json.writeValueAsString(new MatchReport(List.of())));
        jdbc.update("INSERT INTO match_run_modes VALUES (?, 'EXTERNAL')", runId);
        var actions =
                IntStream.rangeClosed(1, 4)
                        .mapToObj(
                                index -> {
                                    int page = (index - 1) % 2;
                                    return new AdviceReport.Action(
                                            "R" + index,
                                            AdviceReport.ActionKind.REWRITE,
                                            "改写 " + index,
                                            "工作经历",
                                            "补充表达",
                                            new AdviceReport.Source(
                                                    evidence.get(page).path("id").asText(),
                                                    page == 0 ? "开发 Agent 工具" : "证据检索"),
                                            "模型建议 " + index,
                                            null,
                                            null);
                                })
                        .toList();
        jdbc.update(
                "INSERT INTO match_advice VALUES (?, 1, ?)",
                runId,
                json.writeValueAsString(new AdviceReport("投递建议", List.of(), List.of(), actions)));
        for (int index = 1; index <= 2; index++) {
            saveReview(
                            session,
                            caseId,
                            runId,
                            "R" + index,
                            "REWRITE",
                            Map.of(
                                    "decision",
                                    "ACCEPTED",
                                    "text",
                                    "用户最终稿 " + index,
                                    "adviceRevision",
                                    1,
                                    "reviewVersion",
                                    0))
                    .expectStatus()
                    .isOk();
        }
        var first =
                Map.of(
                        "runId",
                        runId,
                        "requirementId",
                        "R1",
                        "kind",
                        "REWRITE",
                        "adviceRevision",
                        1,
                        "reviewVersion",
                        1);
        var second =
                Map.of(
                        "runId",
                        runId,
                        "requirementId",
                        "R2",
                        "kind",
                        "REWRITE",
                        "adviceRevision",
                        1,
                        "reviewVersion",
                        1);
        var request =
                Map.of(
                        "baseVersionId",
                        resumeId,
                        "jobSnapshotId",
                        jobId,
                        "selectedEdits",
                        List.of(first, second),
                        "idempotencyKey",
                        "word-copy");
        var unapproved =
                Map.of(
                        "runId",
                        runId,
                        "requirementId",
                        "R3",
                        "kind",
                        "REWRITE",
                        "adviceRevision",
                        1,
                        "reviewVersion",
                        1);
        applyWord(
                        session,
                        caseId,
                        Map.of(
                                "baseVersionId",
                                resumeId,
                                "jobSnapshotId",
                                jobId,
                                "selectedEdits",
                                List.of(unapproved),
                                "idempotencyKey",
                                "unapproved"))
                .expectStatus()
                .isEqualTo(HttpStatus.CONFLICT);
        Path originalPath = dataDirectory.resolve("artifacts").resolve(resumeId + ".docx");
        try {
            Files.write(originalPath, new byte[] {1, 2, 3});
            applyWord(session, caseId, request).expectStatus().isEqualTo(HttpStatus.CONFLICT);
            client.get()
                    .uri("/api/cases/{id}/versions", caseId)
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .json("[]");
        } finally {
            Files.write(originalPath, original);
        }
        var concurrent =
                CompletableFuture.supplyAsync(
                        () ->
                                applyWord(session, caseId, request)
                                        .expectStatus()
                                        .isOk()
                                        .expectBody(JsonNode.class)
                                        .returnResult()
                                        .getResponseBody());
        String copyId =
                applyWord(session, caseId, request)
                        .expectStatus()
                        .isOk()
                        .expectBody(JsonNode.class)
                        .returnResult()
                        .getResponseBody()
                        .path("id")
                        .asText();
        assertThat(copyId).isNotBlank().isNotEqualTo(resumeId);
        assertThat(concurrent.get().path("id").asText()).isEqualTo(copyId);
        applyWord(session, caseId, request)
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.id")
                .isEqualTo(copyId);
        applyWord(
                        session,
                        caseId,
                        Map.of(
                                "baseVersionId",
                                resumeId,
                                "jobSnapshotId",
                                jobId,
                                "selectedEdits",
                                List.of(first),
                                "idempotencyKey",
                                "word-copy"))
                .expectStatus()
                .isEqualTo(HttpStatus.CONFLICT);
        client.get()
                .uri("/api/cases/{id}/versions/{versionId}", caseId, copyId)
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.changes.length()")
                .isEqualTo(2)
                .jsonPath("$.changes[0].after")
                .isEqualTo("用户最终稿 1");
        byte[] downloaded =
                client.get()
                        .uri("/api/cases/{id}/versions/{versionId}/file", caseId, copyId)
                        .exchange()
                        .expectStatus()
                        .isOk()
                        .expectHeader()
                        .exists("Content-Disposition")
                        .expectBody()
                        .returnResult()
                        .getResponseBody();
        try (var document = new XWPFDocument(new ByteArrayInputStream(downloaded))) {
            assertThat(document.getParagraphs().getFirst().getText()).isEqualTo("用户最终稿 1");
            assertThat(document.getTables().getFirst().getRow(0).getCell(0).getText())
                    .isEqualTo("用户最终稿 2");
            assertThat(document.getParagraphs().getLast().getText()).isEqualTo("保留原段落");
        }
        assertThat(Files.readAllBytes(originalPath)).isEqualTo(original);
        client.get()
                .uri("/api/cases/{id}/versions/{versionId}/file", createCase(session), copyId)
                .exchange()
                .expectStatus()
                .isNotFound();
        saveJob(session, caseId, Map.of("text", "更新岗位要求。")).expectStatus().isOk();
        applyWord(
                        session,
                        caseId,
                        Map.of(
                                "baseVersionId",
                                resumeId,
                                "jobSnapshotId",
                                jobId,
                                "selectedEdits",
                                List.of(first, second),
                                "idempotencyKey",
                                "old-input"))
                .expectStatus()
                .isEqualTo(HttpStatus.CONFLICT);
        client.get()
                .uri("/api/cases/{id}/versions", caseId)
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.length()")
                .isEqualTo(1)
                .jsonPath("$[0].id")
                .isEqualTo(copyId);
    }

    private WebTestClient.ResponseSpec applyWord(
            String session, String caseId, Map<String, ?> input) {
        Csrf token = csrf(session);
        return client.post()
                .uri("/api/cases/{id}/apply", caseId)
                .cookie("SESSION", session)
                .header(token.headerName(), token.token())
                .bodyValue(input)
                .exchange();
    }

    private void verifyRewriteReview(String session, String caseId, String runId) {
        String path = "/api/cases/{id}/runs/{runId}/advice/reviews";
        client.get()
                .uri(path, caseId, runId)
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .json("[]");
        String edited = "具备三年 Go 开发经验，参与智能体工具研发。";
        var acceptance =
                Map.of(
                        "decision",
                        "ACCEPTED",
                        "text",
                        edited,
                        "adviceRevision",
                        2,
                        "reviewVersion",
                        0);
        for (int attempt = 0; attempt < 2; attempt++) {
            saveReview(session, caseId, runId, "R2", "CONFIRM", acceptance)
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.version")
                    .isEqualTo(1)
                    .jsonPath("$.text")
                    .isEqualTo(edited);
        }
        saveReview(
                        session,
                        caseId,
                        runId,
                        "R2",
                        "CONFIRM",
                        Map.of(
                                "decision",
                                "ACCEPTED",
                                "text",
                                "过期编辑",
                                "adviceRevision",
                                2,
                                "reviewVersion",
                                0))
                .expectStatus()
                .isEqualTo(HttpStatus.CONFLICT);
        saveReview(
                        session,
                        caseId,
                        runId,
                        "R1",
                        "REWRITE",
                        Map.of("decision", "SKIPPED", "adviceRevision", 2, "reviewVersion", 0))
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.decision")
                .isEqualTo("SKIPPED");
        client.get()
                .uri(path, caseId, runId)
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$[?(@.requirementId == 'R2')].text")
                .isEqualTo(edited)
                .jsonPath("$[?(@.requirementId == 'R1')].decision")
                .isEqualTo("SKIPPED");
    }

    private WebTestClient.ResponseSpec saveReview(
            String session,
            String caseId,
            String runId,
            String requirementId,
            String kind,
            Map<String, ?> input) {
        Csrf token = csrf(session);
        return client.put()
                .uri(
                        "/api/cases/{id}/runs/{runId}/advice/reviews/{requirementId}/{kind}",
                        caseId,
                        runId,
                        requirementId,
                        kind)
                .cookie("SESSION", session)
                .header(token.headerName(), token.token())
                .bodyValue(input)
                .exchange();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reportsAnActionableAnalysisErrorAndKeepsSavedMaterials(boolean modelOutputInvalid)
            throws Exception {
        doReturn(true).when(engine).externalEnabled();
        String outputFailure = "模型引用的文字未逐字出现在对应的简历证据中。";
        if (modelOutputInvalid) {
            doReturn(Flux.error(new MatchOutputException(outputFailure)))
                    .when(engine)
                    .match(anyString(), anyString(), any(), anyList());
        }
        String session = localSession();
        String caseId = createCase(session);
        String resumeId =
                upload(session, caseId, "候选人.docx", docx())
                        .expectStatus()
                        .isCreated()
                        .expectBody(JsonNode.class)
                        .returnResult()
                        .getResponseBody()
                        .path("id")
                        .asText();
        String jd =
                modelOutputInvalid
                        ? "开发 Agent 工具。"
                        : IntStream.rangeClosed(1, 101)
                                .mapToObj(i -> "岗位技能 " + i)
                                .collect(Collectors.joining("\n"));
        String jobId =
                saveJob(session, caseId, Map.of("text", jd))
                        .expectStatus()
                        .isOk()
                        .expectBody(JsonNode.class)
                        .returnResult()
                        .getResponseBody()
                        .path("id")
                        .asText();
        String runId =
                startAnalysis(session, caseId, resumeId, jobId)
                        .expectStatus()
                        .isAccepted()
                        .expectBody(JsonNode.class)
                        .returnResult()
                        .getResponseBody()
                        .path("runId")
                        .asText();

        var failure = analysisEvents(session, caseId, runId, null).getLast();
        assertThat(failure.event()).isEqualTo("run.failed");
        assertThat(failure.data().path("message").asText())
                .contains(modelOutputInvalid ? outputFailure : "100");
        client.get()
                .uri("/api/cases/{id}/analyses", caseId)
                .cookie("SESSION", session)
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.status")
                .isEqualTo("FAILED")
                .jsonPath("$.message")
                .isEqualTo(failure.data().path("message").asText());
        client.get()
                .uri("/api/cases/{id}", caseId)
                .cookie("SESSION", session)
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.job.text")
                .isEqualTo(jd)
                .jsonPath("$.resume.id")
                .isEqualTo(resumeId);
    }

    @Test
    void rejectsInvalidInputsAndAcceptsCorrections() throws Exception {
        String session = localSession();
        String caseId = createCase(session);

        upload(session, caseId, "候选人.txt", docx())
                .expectStatus()
                .isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
        upload(session, caseId, "候选人.docx", new byte[] {1, 2, 3}).expectStatus().isBadRequest();
        upload(session, caseId, "大文件.docx", new byte[10 * 1024 * 1024 + 1])
                .expectStatus()
                .isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
        saveJob(session, caseId, Map.of("text", " \n ")).expectStatus().isBadRequest();
        saveJob(session, caseId, Map.of("text", "岗位描述", "sourceUrl", "file:///resume.docx"))
                .expectStatus()
                .isBadRequest();

        upload(session, caseId, "候选人.docx", docx()).expectStatus().isCreated();
        saveJob(session, caseId, Map.of("text", "岗位描述"))
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.text")
                .isEqualTo("岗位描述");
    }

    private List<ServerSentEvent<JsonNode>> analysisEvents(
            String session, String caseId, String runId, String lastEventId) {
        var request =
                client.get()
                        .uri("/api/cases/{id}/runs/{runId}/events", caseId, runId)
                        .cookie("SESSION", session)
                        .accept(MediaType.TEXT_EVENT_STREAM);
        if (lastEventId != null) {
            request.header("Last-Event-ID", lastEventId);
        }
        return request.exchange()
                .expectStatus()
                .isOk()
                .expectHeader()
                .contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM)
                .returnResult(new ParameterizedTypeReference<ServerSentEvent<JsonNode>>() {})
                .getResponseBody()
                .collectList()
                .block(Duration.ofSeconds(20));
    }

    private WebTestClient.ResponseSpec startAnalysis(
            String session, String caseId, String resumeId, String jobId) {
        Csrf token = csrf(session);
        return client.post()
                .uri("/api/cases/{id}/analyses", caseId)
                .cookie("SESSION", session)
                .header(token.headerName(), token.token())
                .bodyValue(Map.of("resumeVersionId", resumeId, "jobSnapshotId", jobId))
                .exchange();
    }

    private String localSession() {
        return csrf(null).sessionId();
    }

    private Csrf csrf(String session) {
        var request = client.get().uri("/api/csrf");
        if (session != null) {
            request.cookie("SESSION", session);
        }
        var result =
                request.exchange().expectStatus().isOk().expectBody(JsonNode.class).returnResult();
        JsonNode csrf = result.getResponseBody();
        var cookie = result.getResponseCookies().getFirst("SESSION");
        return new Csrf(
                csrf.path("token").asText(),
                csrf.path("headerName").asText(),
                cookie == null ? session : cookie.getValue());
    }

    private String createCase(String session) {
        Csrf csrf = csrf(session);
        return client.post()
                .uri("/api/cases")
                .cookie("SESSION", session)
                .header(csrf.headerName(), csrf.token())
                .exchange()
                .expectStatus()
                .isCreated()
                .expectBody(JsonNode.class)
                .returnResult()
                .getResponseBody()
                .path("id")
                .asText();
    }

    private JsonNode blocks(String session, String caseId, String versionId) {
        return client.get()
                .uri("/api/cases/{id}/resumes/{versionId}/blocks", caseId, versionId)
                .cookie("SESSION", session)
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody(JsonNode.class)
                .returnResult()
                .getResponseBody();
    }

    private WebTestClient.ResponseSpec upload(
            String session, String caseId, String fileName, byte[] bytes) {
        MultipartBodyBuilder body = new MultipartBodyBuilder();
        body.part("file", new ByteArrayResource(bytes)).filename(fileName);
        Csrf csrf = csrf(session);
        return client.post()
                .uri("/api/cases/{id}/resumes", caseId)
                .cookie("SESSION", session)
                .header(csrf.headerName(), csrf.token())
                .body(BodyInserters.fromMultipartData(body.build()))
                .exchange();
    }

    private WebTestClient.ResponseSpec saveJob(
            String session, String caseId, Map<String, String> job) {
        Csrf csrf = csrf(session);
        return client.put()
                .uri("/api/cases/{id}/job", caseId)
                .cookie("SESSION", session)
                .header(csrf.headerName(), csrf.token())
                .bodyValue(job)
                .exchange();
    }

    private byte[] docx() throws IOException {
        try (var document = new XWPFDocument();
                var bytes = new ByteArrayOutputStream()) {
            var paragraph = document.createParagraph();
            paragraph.createRun().setText("开发 ");
            paragraph.createRun().setText("Agent 工具");
            document.createTable(1, 1).getRow(0).getCell(0).setText("证据检索");
            document.createParagraph().createRun().setText("保留原段落");
            document.write(bytes);
            return bytes.toByteArray();
        }
    }

    private record Csrf(String token, String headerName, String sessionId) {}
}
