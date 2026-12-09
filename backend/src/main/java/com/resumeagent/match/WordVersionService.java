package com.resumeagent.match;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.resumeagent.casework.CaseNotFoundException;
import com.resumeagent.casework.CaseStore;
import com.resumeagent.casework.ContentHash;
import com.resumeagent.match.AdviceReport.ActionKind;
import com.resumeagent.match.AdviceReviewService.Decision;
import com.resumeagent.memory.ConfirmedFactStore;
import com.resumeagent.resume.DocxVersionWriter;
import com.resumeagent.resume.ResumeService;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.apache.poi.ooxml.POIXMLException;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
@DependsOnDatabaseInitialization
class WordVersionService {
    private static final Logger LOGGER = LoggerFactory.getLogger(WordVersionService.class);
    private static final Pattern VERSION_FILE =
            Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.docx");
    private static final Pattern STAGING_FILE = Pattern.compile("word-[0-9]+\\.tmp");
    private static final String VERSION_SCOPE =
            """
            FROM word_versions v JOIN workbench_cases c ON c.id = v.case_id
            WHERE c.owner_id = ? AND c.id = ?
            """;

    private final CaseStore cases;
    private final ResumeService resumes;
    private final MatchRunStore runs;
    private final AdviceService advice;
    private final AdviceReviewService reviews;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final Path directory;

    WordVersionService(
            CaseStore cases,
            ResumeService resumes,
            MatchRunStore runs,
            AdviceService advice,
            AdviceReviewService reviews,
            JdbcTemplate jdbc,
            TransactionTemplate transactions,
            ObjectMapper json,
            @Value("${resume-agent.data-directory}") Path dataDirectory)
            throws IOException {
        this.cases = cases;
        this.resumes = resumes;
        this.runs = runs;
        this.advice = advice;
        this.reviews = reviews;
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.json = json;
        this.directory =
                Files.createDirectories(dataDirectory.toAbsolutePath().resolve("word-versions"));
        cleanUnregisteredFiles();
    }

    Version apply(String owner, String caseId, ApplyRequest request) throws IOException {
        ApplyRequest input = validated(request);
        var materials = cases.find(owner, caseId);
        String requestHash = ContentHash.sha256(encode(input).getBytes(StandardCharsets.UTF_8));
        var existing = replay(owner, caseId, input.idempotencyKey(), requestHash);
        if (existing.isPresent()) return existing.get();
        if (materials.resume() == null
                || materials.job() == null
                || !input.baseVersionId().equals(materials.resume().id())
                || !input.jobSnapshotId().equals(materials.job().id())) {
            throw MatchRunStore.materialsChanged();
        }
        List<Change> changes = approvedChanges(owner, caseId, input);
        byte[] original = resumes.readOriginalDocx(materials.resume());
        byte[] output;
        try {
            output =
                    DocxVersionWriter.write(
                            original,
                            changes.stream()
                                    .map(
                                            change ->
                                                    new DocxVersionWriter.Edit(
                                                            change.before(), change.after()))
                                    .toList());
        } catch (DocxVersionWriter.UnwritableEdit failure) {
            throw new ResponseStatusException(
                    HttpStatus.UNPROCESSABLE_ENTITY, failure.getMessage());
        } catch (POIXMLException | IllegalArgumentException | IOException failure) {
            throw new ResponseStatusException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "无法写入 Word 文件，请检查原件或使用「复制改写」。", failure);
        }
        String versionId = UUID.randomUUID().toString();
        String baseName = materials.resume().fileName();
        var version =
                new Version(
                        versionId,
                        input.baseVersionId(),
                        input.jobSnapshotId(),
                        baseName.substring(0, baseName.length() - 5) + "（改写副本）.docx",
                        ContentHash.sha256(output),
                        Instant.now(),
                        changes);
        return publish(owner, caseId, input, requestHash, version, output);
    }

    List<Version> list(String owner, String caseId) {
        cases.find(owner, caseId);
        return jdbc.query(
                "SELECT v.version_json " + VERSION_SCOPE + " ORDER BY v.rowid DESC",
                (row, index) -> decode(row.getString(1)),
                owner,
                caseId);
    }

    Version find(String owner, String caseId, String versionId) {
        return jdbc
                .query(
                        "SELECT v.version_json " + VERSION_SCOPE + " AND v.id = ?",
                        (row, index) -> decode(row.getString(1)),
                        owner,
                        caseId,
                        versionId)
                .stream()
                .findFirst()
                .orElseThrow(CaseNotFoundException::new);
    }

    Download download(String owner, String caseId, String versionId) throws IOException {
        Version version = find(owner, caseId, versionId);
        Path path = artifact(version.id());
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Word 副本文件不存在。");
        }
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readAllBytes();
            if (!ContentHash.sha256(bytes).equals(version.sha256())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Word 副本文件已变化。");
            }
            return new Download(version.fileName(), bytes);
        }
    }

    private Version publish(
            String owner,
            String caseId,
            ApplyRequest input,
            String requestHash,
            Version version,
            byte[] output)
            throws IOException {
        Path staging = Files.createTempFile(directory, "word-", ".tmp");
        Path target = artifact(version.id());
        boolean committed = false;
        try {
            Files.write(staging, output);
            try (var file = Files.newInputStream(staging);
                    var document = new XWPFDocument(file)) {
                if (document.getBodyElements().isEmpty()) {
                    throw new IOException("Generated Word version has no body content");
                }
            }
            Version saved =
                    transactions.execute(
                            transaction -> {
                                // Acquire SQLite's writer lock before reading the approvals to be
                                // published.
                                int present =
                                        jdbc.update(
                                                "UPDATE workbench_cases SET updated_at = updated_at WHERE id = ? AND owner_id = ?",
                                                caseId,
                                                owner);
                                if (present == 0) throw new CaseNotFoundException();
                                var existing =
                                        replay(owner, caseId, input.idempotencyKey(), requestHash);
                                if (existing.isPresent()) return existing.get();
                                if (!approvedChanges(owner, caseId, input)
                                        .equals(version.changes())) {
                                    throw reviewChanged();
                                }
                                try {
                                    Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
                                } catch (IOException failure) {
                                    throw new UncheckedIOException(failure);
                                }
                                jdbc.update(
                                        "INSERT INTO word_versions (id, case_id, idempotency_key, request_hash, version_json) VALUES (?, ?, ?, ?, ?)",
                                        version.id(),
                                        caseId,
                                        input.idempotencyKey(),
                                        requestHash,
                                        encode(version));
                                return version;
                            });
            committed = version.id().equals(saved.id());
            return saved;
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        } finally {
            deleteArtifact(staging);
            if (!committed) deleteArtifact(target);
        }
    }

    private List<Change> approvedChanges(String owner, String caseId, ApplyRequest input) {
        var first = input.selectedEdits().getFirst();
        var run = runs.find(owner, caseId, first.runId());
        if (!run.resumeVersionId().equals(input.baseVersionId())
                || !run.jobSnapshotId().equals(input.jobSnapshotId())) {
            throw MatchRunStore.materialsChanged();
        }
        var document = advice.currentDocument(owner, caseId, run.runId());
        if (document.revision() != first.adviceRevision()) throw reviewChanged();
        var accepted =
                reviews.list(owner, caseId, run.runId()).stream()
                        .filter(review -> review.decision() == Decision.ACCEPTED)
                        .toList();

        return input.selectedEdits().stream()
                .map(
                        selection -> {
                            var action =
                                    document.report().actions().stream()
                                            .filter(
                                                    item ->
                                                            item.requirementId()
                                                                            .equals(
                                                                                    selection
                                                                                            .requirementId())
                                                                    && item.kind()
                                                                            == selection.kind())
                                            .findFirst()
                                            .orElseThrow(WordVersionService::reviewChanged);
                            var review =
                                    accepted.stream()
                                            .filter(
                                                    item ->
                                                            item.requirementId()
                                                                            .equals(
                                                                                    selection
                                                                                            .requirementId())
                                                                    && item.kind()
                                                                            == selection.kind()
                                                                    && item.version()
                                                                            == selection
                                                                                    .reviewVersion())
                                            .findFirst()
                                            .orElseThrow(WordVersionService::reviewChanged);
                            if (action.source() == null
                                    || ConfirmedFactStore.isEvidence(action.source().blockId())
                                    || missing(action.source().quote())) {
                                throw new ResponseStatusException(
                                        HttpStatus.UNPROCESSABLE_ENTITY,
                                        "这条改写没有可定位的简历原句，请使用「复制改写」。");
                            }
                            return new Change(
                                    selection,
                                    action.title(),
                                    action.source().quote(),
                                    review.text());
                        })
                .toList();
    }

    private Optional<Version> replay(String owner, String caseId, String key, String hash) {
        return jdbc
                .query(
                        "SELECT v.request_hash, v.version_json "
                                + VERSION_SCOPE
                                + " AND v.idempotency_key = ?",
                        (row, index) -> {
                            if (!hash.equals(row.getString(1))) {
                                throw new ResponseStatusException(
                                        HttpStatus.CONFLICT, "提交标识已用于其他改写，请重新选择后生成。");
                            }
                            return decode(row.getString(2));
                        },
                        owner,
                        caseId,
                        key)
                .stream()
                .findFirst();
    }

    private static ApplyRequest validated(ApplyRequest request) {
        if (request == null
                || missing(request.baseVersionId())
                || missing(request.jobSnapshotId())
                || missing(request.idempotencyKey())
                || request.idempotencyKey().length() > 128
                || request.selectedEdits() == null
                || request.selectedEdits().isEmpty()
                || request.selectedEdits().size() > 100) {
            throw invalidSelection();
        }
        var seen = new HashSet<List<String>>();
        SelectedEdit first = request.selectedEdits().getFirst();
        for (SelectedEdit edit : request.selectedEdits()) {
            if (edit == null
                    || missing(edit.runId())
                    || missing(edit.requirementId())
                    || edit.kind() == null
                    || edit.adviceRevision() < 1
                    || edit.reviewVersion() < 1
                    || !edit.runId().equals(first.runId())
                    || edit.adviceRevision() != first.adviceRevision()
                    || !seen.add(List.of(edit.requirementId(), edit.kind().name()))) {
                throw invalidSelection();
            }
        }
        var sorted =
                request.selectedEdits().stream()
                        .sorted(
                                Comparator.comparing(SelectedEdit::requirementId)
                                        .thenComparing(SelectedEdit::kind))
                        .toList();
        return new ApplyRequest(
                request.baseVersionId(), request.jobSnapshotId(), sorted, request.idempotencyKey());
    }

    private static boolean missing(String value) {
        return value == null || value.isBlank();
    }

    private static ResponseStatusException invalidSelection() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择同一份报告中已采纳的改写。");
    }

    private static ResponseStatusException reviewChanged() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "审阅结果已更新或尚未采纳，请重新核对后生成。");
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot serialize Word version", failure);
        }
    }

    private Version decode(String value) {
        try {
            return json.readValue(value, Version.class);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot read Word version", failure);
        }
    }

    private Path artifact(String versionId) {
        String name = versionId + ".docx";
        if (!VERSION_FILE.matcher(name).matches())
            throw new IllegalStateException("Invalid Word version ID");
        return directory.resolve(name);
    }

    private void cleanUnregisteredFiles() throws IOException {
        var registered =
                new HashSet<>(jdbc.queryForList("SELECT id FROM word_versions", String.class));
        try (var files = Files.newDirectoryStream(directory)) {
            for (Path path : files) {
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
                String name = path.getFileName().toString();
                if (STAGING_FILE.matcher(name).matches()
                        || VERSION_FILE.matcher(name).matches()
                                && !registered.contains(name.substring(0, 36))) {
                    deleteArtifact(path);
                }
            }
        }
    }

    private static void deleteArtifact(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException failure) {
            LOGGER.warn("Unable to remove unregistered Word file {}", path.getFileName());
        }
    }

    record ApplyRequest(
            String baseVersionId,
            String jobSnapshotId,
            List<SelectedEdit> selectedEdits,
            String idempotencyKey) {}

    record SelectedEdit(
            String runId,
            String requirementId,
            ActionKind kind,
            int adviceRevision,
            int reviewVersion) {}

    record Change(SelectedEdit selection, String title, String before, String after) {}

    record Version(
            String id,
            String baseVersionId,
            String jobSnapshotId,
            String fileName,
            String sha256,
            Instant createdAt,
            List<Change> changes) {}

    record Download(String fileName, byte[] bytes) {}
}
