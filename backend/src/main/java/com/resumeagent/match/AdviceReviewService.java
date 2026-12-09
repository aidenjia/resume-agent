package com.resumeagent.match;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.resumeagent.casework.ContentHash;
import com.resumeagent.match.AdviceReport.Action;
import com.resumeagent.match.AdviceReport.ActionKind;
import java.util.List;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class AdviceReviewService {
    private static final int MAX_TEXT = 3000;
    private static final String CURRENT_ADVICE =
            """
            EXISTS (SELECT 1 FROM match_advice WHERE run_id = ? AND revision = ?)
            AND
            """
                    + AdviceService.CURRENT_MATERIALS;

    private final AdviceService advice;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    AdviceReviewService(AdviceService advice, JdbcTemplate jdbc, ObjectMapper json) {
        this.advice = advice;
        this.jdbc = jdbc;
        this.json = json;
    }

    List<Review> list(String owner, String caseId, String runId) {
        var document = advice.currentDocument(owner, caseId, runId);
        var saved =
                jdbc.query(
                        "SELECT suggestion_hash, decision, final_text, version FROM rewrite_reviews WHERE run_id = ?",
                        (row, index) ->
                                new Stored(
                                        row.getString("suggestion_hash"),
                                        Decision.valueOf(row.getString("decision")),
                                        row.getString("final_text"),
                                        row.getInt("version")),
                        runId);
        return document.report().actions().stream()
                .filter(AdviceReviewService::hasDraft)
                .flatMap(
                        action -> {
                            String key = fingerprint(action);
                            return saved.stream()
                                    .filter(entry -> entry.hash().equals(key))
                                    .map(entry -> entry.toReview(action));
                        })
                .toList();
    }

    Review save(
            String owner,
            String caseId,
            String runId,
            String requirementId,
            ActionKind kind,
            Change change) {
        var document = advice.currentDocument(owner, caseId, runId);
        String text = validatedText(change);
        if (document.revision() != change.adviceRevision()) throw changed();
        var action =
                document.report().actions().stream()
                        .filter(
                                item ->
                                        item.requirementId().equals(requirementId)
                                                && item.kind() == kind)
                        .filter(AdviceReviewService::hasDraft)
                        .findFirst()
                        .orElseThrow(
                                () ->
                                        new ResponseStatusException(
                                                HttpStatus.NOT_FOUND, "找不到可审阅的改写稿。"));
        String hash = fingerprint(action);

        int affected;
        if (change.reviewVersion() == 0) {
            affected =
                    jdbc.update(
                            """
                    INSERT INTO rewrite_reviews (run_id, suggestion_hash, decision, final_text, version)
                    SELECT ?, ?, ?, ?, 1 WHERE
                    """
                                    + CURRENT_ADVICE
                                    + " ON CONFLICT (run_id, suggestion_hash) DO NOTHING",
                            runId,
                            hash,
                            change.decision().name(),
                            text,
                            runId,
                            change.adviceRevision(),
                            runId);
        } else {
            affected =
                    jdbc.update(
                            """
                    UPDATE rewrite_reviews SET decision = ?, final_text = ?, version = version + 1
                    WHERE run_id = ? AND suggestion_hash = ? AND version = ? AND
                    """
                                    + CURRENT_ADVICE,
                            change.decision().name(),
                            text,
                            runId,
                            hash,
                            change.reviewVersion(),
                            runId,
                            change.adviceRevision(),
                            runId);
        }
        if (affected == 0) {
            if (advice.currentDocument(owner, caseId, runId).revision()
                    != change.adviceRevision()) {
                throw changed();
            }
            return jdbc
                    .query(
                            "SELECT decision, final_text, version FROM rewrite_reviews WHERE run_id = ? AND suggestion_hash = ?",
                            (row, index) ->
                                    new Stored(
                                            hash,
                                            Decision.valueOf(row.getString("decision")),
                                            row.getString("final_text"),
                                            row.getInt("version")),
                            runId,
                            hash)
                    .stream()
                    .filter(
                            entry ->
                                    entry.version() == change.reviewVersion() + 1
                                            && entry.decision() == change.decision()
                                            && Objects.equals(entry.text(), text))
                    .findFirst()
                    .map(entry -> entry.toReview(action))
                    .orElseThrow(AdviceReviewService::changed);
        }
        return new Review(requirementId, kind, change.decision(), text, change.reviewVersion() + 1);
    }

    private static String validatedText(Change change) {
        if (change.decision() == null
                || change.adviceRevision() < 1
                || change.reviewVersion() < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请提交完整的审阅决定。");
        }
        String text = change.text() == null ? "" : change.text().strip();
        if (change.decision() == Decision.SKIPPED && text.isEmpty()) return null;
        if (change.decision() == Decision.ACCEPTED && !text.isBlank() && text.length() <= MAX_TEXT)
            return text;
        throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST, "采纳时请填写 1 至 3000 字的最终稿，跳过时无需提交文字。");
    }

    private static boolean hasDraft(Action action) {
        String draft =
                action.resolution() != null && action.resolution().draft() != null
                        ? action.resolution().draft()
                        : action.draft();
        return draft != null && !draft.isBlank();
    }

    private String fingerprint(Action action) {
        try {
            return ContentHash.sha256(json.writeValueAsBytes(action));
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot identify rewrite suggestion", failure);
        }
    }

    private static ResponseStatusException changed() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "建议或审阅结果已更新，请重新读取后再保存。");
    }

    enum Decision {
        ACCEPTED,
        SKIPPED
    }

    record Change(Decision decision, String text, int adviceRevision, int reviewVersion) {}

    record Review(
            String requirementId, ActionKind kind, Decision decision, String text, int version) {}

    private record Stored(String hash, Decision decision, String text, int version) {
        Review toReview(Action action) {
            return new Review(action.requirementId(), action.kind(), decision, text, version);
        }
    }
}
