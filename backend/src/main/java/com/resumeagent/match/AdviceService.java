package com.resumeagent.match;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.resumeagent.agent.AdviceModel;
import com.resumeagent.casework.CaseSnapshot.ResumeBlock;
import com.resumeagent.casework.CaseStore;
import com.resumeagent.match.AdviceReport.Action;
import com.resumeagent.match.AdviceReport.ActionKind;
import com.resumeagent.match.AdviceReport.Resolution;
import com.resumeagent.memory.ConfirmedFactStore;
import com.resumeagent.memory.ConfirmedFactStore.Fact;
import com.resumeagent.memory.ConfirmedFactStore.Source;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@DependsOnDatabaseInitialization
class AdviceService {
    static final String CURRENT_MATERIALS =
            """
            EXISTS (
                SELECT 1 FROM match_runs r
                JOIN workbench_cases c ON c.id = r.case_id
                WHERE r.id = ? AND c.active_resume_id = r.resume_version_id
                AND c.active_job_id = r.job_snapshot_id
            )
            """;

    private final CaseStore cases;
    private final MatchRunStore runs;
    private final AdviceModel model;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ConfirmedFactStore facts;
    private final Map<String, CompletableFuture<Document>> pending = new ConcurrentHashMap<>();

    AdviceService(
            CaseStore cases,
            MatchRunStore runs,
            AdviceModel model,
            JdbcTemplate jdbc,
            ObjectMapper json,
            ConfirmedFactStore facts) {
        this.cases = cases;
        this.runs = runs;
        this.model = model;
        this.jdbc = jdbc;
        this.json = json;
        this.facts = facts;
    }

    Optional<Document> find(String owner, String caseId, String runId) {
        runs.find(owner, caseId, runId);
        return stored(runId);
    }

    Document currentDocument(String owner, String caseId, String runId) {
        requireCurrent(owner, caseId, runId);
        return stored(runId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "请先生成投递建议。"));
    }

    Fact saveFact(String owner, Source source) {
        if (source.caseId() == null
                || source.caseId().isBlank()
                || source.runId() == null
                || source.runId().isBlank()
                || source.requirementId() == null
                || source.requirementId().isBlank()
                || source.adviceRevision() < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少有效的事实来源。");
        }
        var run = requireCurrent(owner, source.caseId(), source.runId());
        var document = stored(source.runId()).orElseThrow(AdviceService::changed);
        if (document.revision() != source.adviceRevision()) throw changed();
        var resolution =
                document.report().actions().stream()
                        .filter(
                                action ->
                                        action.kind() == ActionKind.CONFIRM
                                                && action.requirementId()
                                                        .equals(source.requirementId())
                                                && action.resolution() != null)
                        .map(Action::resolution)
                        .findFirst()
                        .orElseThrow(
                                () ->
                                        new ResponseStatusException(
                                                HttpStatus.CONFLICT, "请先在原对话中确认这条事实。"));
        var item =
                run.report().items().stream()
                        .filter(entry -> entry.requirement().id().equals(source.requirementId()))
                        .findFirst()
                        .orElseThrow(AdviceService::changed);
        return facts.save(owner, source, resolution.fact(), item.requirement().text());
    }

    Document generate(String owner, String caseId, String runId) {
        var run = requireCurrent(owner, caseId, runId);
        var result = new CompletableFuture<Document>();
        var current = pending.putIfAbsent(runId, result);
        if (current != null) {
            try {
                var document = current.join();
                requireCurrent(owner, caseId, runId);
                return document;
            } catch (CompletionException failed) {
                if (failed.getCause() instanceof RuntimeException cause) throw cause;
                throw failed;
            }
        }
        try {
            var document = generateOnce(owner, caseId, run);
            result.complete(document);
            return document;
        } catch (RuntimeException | Error failed) {
            result.completeExceptionally(failed);
            throw failed;
        } finally {
            pending.remove(runId, result);
        }
    }

    private Document generateOnce(String owner, String caseId, MatchRun run) {
        String runId = run.runId();
        var existing = stored(runId);
        if (existing.isPresent()) return existing.get();
        var active = activeFacts(owner, run);
        var items = run.report().items();
        var blocks = new ArrayList<>(cases.blocks(owner, caseId, run.resumeVersionId()));
        active.stream().map(Fact::toEvidence).forEach(blocks::add);
        var byId =
                items.stream()
                        .collect(
                                Collectors.toMap(
                                        item -> item.requirement().id(), Function.identity()));
        var report =
                checked(
                        () ->
                                AdviceValidator.validate(
                                        model.diagnose(items, blocks),
                                        byId,
                                        model.outboundEvidence(items, blocks)));
        report = completeMissingDraft(report, byId, items, blocks);
        activeFacts(owner, run);
        jdbc.update(
                "INSERT INTO match_advice (run_id, revision, report_json) SELECT ?, 1, ? WHERE "
                        + CURRENT_MATERIALS
                        + " ON CONFLICT(run_id) DO NOTHING",
                runId,
                encode(report),
                runId);
        requireCurrent(owner, caseId, runId);
        return stored(runId).orElseThrow(MatchRunStore::materialsChanged);
    }

    private List<Fact> activeFacts(String owner, MatchRun run) {
        var ids =
                run.report().items().stream()
                        .flatMap(item -> item.evidenceIds().stream())
                        .filter(ConfirmedFactStore::isEvidence)
                        .collect(Collectors.toSet());
        var active = facts.activeByEvidenceIds(owner, ids);
        if (active.size() != ids.size()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "引用的长期事实已修改或撤回，请重新分析岗位。");
        }
        return active;
    }

    private AdviceReport completeMissingDraft(
            AdviceReport report,
            Map<String, MatchReport.Item> byId,
            List<MatchReport.Item> items,
            List<ResumeBlock> blocks) {
        if (report.actions().stream().anyMatch(action -> action.draft() != null)) return report;
        var action =
                report.actions().stream()
                        .filter(
                                entry ->
                                        entry.kind() == ActionKind.REWRITE
                                                && entry.source() != null)
                        .findFirst()
                        .orElseGet(() -> rewriteFromStrength(report));
        if (action == null) return report;

        String quote = action.source().quote();
        var requirement = byId.get(action.requirementId()).requirement();
        try {
            String maskedRequirement = model.redactText(requirement.text(), items, blocks);
            String draft =
                    AdviceValidator.rewrittenDraft(model.rewrite(quote, maskedRequirement), quote);
            if (draft == null) return report;
            var actions = new ArrayList<>(report.actions());
            int index = actions.indexOf(action);
            if (index < 0) actions.add(action.withDraft(draft));
            else actions.set(index, action.withDraft(draft));
            return new AdviceReport(
                    report.summary(), report.focus(), report.strengths(), List.copyOf(actions));
        } catch (MatchOutputException | ResponseStatusException failed) {
            // The focused rewrite is optional once the rest of the advice is verified.
            return report;
        }
    }

    private static Action rewriteFromStrength(AdviceReport report) {
        if (report.actions().size() >= AdviceValidator.MAX_ACTIONS) return null;
        return report.strengths().stream()
                .max(Comparator.comparingInt(strength -> strength.source().quote().length()))
                .map(
                        strength ->
                                new Action(
                                        strength.requirementId(),
                                        ActionKind.REWRITE,
                                        strength.title(),
                                        strength.placement(),
                                        "把已核对且与岗位相关的经历写得更清楚。",
                                        strength.source(),
                                        null,
                                        null,
                                        null))
                .orElse(null);
    }

    Document confirm(
            String owner,
            String caseId,
            String runId,
            String requirementId,
            String fact,
            int revision) {
        var run = requireCurrent(owner, caseId, runId);
        if (fact == null || fact.isBlank() || fact.strip().length() > 1500 || revision < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入 1 至 1500 字的确认事实。");
        }
        String confirmed = fact.strip();
        var document =
                stored(runId)
                        .orElseThrow(
                                () ->
                                        new ResponseStatusException(
                                                HttpStatus.CONFLICT, "请先生成投递建议。"));
        var report = document.report();
        var action =
                report.actions().stream()
                        .filter(
                                entry ->
                                        entry.kind() == ActionKind.CONFIRM
                                                && entry.requirementId().equals(requirementId))
                        .findFirst()
                        .orElseThrow(
                                () ->
                                        new ResponseStatusException(
                                                HttpStatus.NOT_FOUND, "找不到这条待确认事项。"));
        if (action.resolution() != null && action.resolution().fact().equals(confirmed))
            return document;
        if (revision != document.revision() || action.resolution() != null) throw changed();
        activeFacts(owner, run);

        var items = run.report().items();
        var item =
                items.stream()
                        .filter(entry -> entry.requirement().id().equals(requirementId))
                        .findFirst()
                        .orElseThrow();
        var blocks = cases.blocks(owner, caseId, run.resumeVersionId());
        String masked = model.redactText(confirmed, items, blocks);
        String requirementText = model.redactText(item.requirement().text(), items, blocks);
        var updated =
                checked(
                        () ->
                                resolve(
                                        action,
                                        confirmed,
                                        masked,
                                        model.reassess(item, action, masked, requirementText)));
        var actions =
                report.actions().stream()
                        .map(entry -> entry == action ? entry.withResolution(updated) : entry)
                        .toList();
        var revised =
                new AdviceReport(report.summary(), report.focus(), report.strengths(), actions);
        activeFacts(owner, run);
        if (jdbc.update(
                        "UPDATE match_advice SET revision = revision + 1, report_json = ? WHERE run_id = ? AND revision = ? AND "
                                + CURRENT_MATERIALS,
                        encode(revised),
                        runId,
                        revision,
                        runId)
                == 0) {
            requireCurrent(owner, caseId, runId);
            var latest = stored(runId).orElseThrow(AdviceService::changed);
            boolean alreadyConfirmed =
                    latest.report().actions().stream()
                            .anyMatch(
                                    entry ->
                                            entry.requirementId().equals(requirementId)
                                                    && entry.resolution() != null
                                                    && confirmed.equals(entry.resolution().fact()));
            if (alreadyConfirmed) return latest;
            throw changed();
        }
        return new Document(revision + 1, revised);
    }

    private Resolution resolve(
            Action action, String fact, String masked, AdviceModel.Assessment result) {
        if (result == null || result.status() == null) throw invalidAssessment();
        String assessment = AdviceValidator.text(result.assessment(), 400);
        if (result.status() == MatchReport.Status.UNKNOWN) {
            return new Resolution(fact, result.status(), assessment, null);
        }
        String quote = AdviceValidator.text(result.quote(), 600);
        if (quote.length() < 2
                || quote.contains("[redacted]")
                || !masked.contains(quote)
                || (result.status() == MatchReport.Status.GAP
                        && !MatchValidator.hasExplicitGap(quote))) {
            throw invalidAssessment();
        }
        String evidence = (action.source() == null ? "" : action.source().quote()) + "\n" + quote;
        String draft =
                result.status() == MatchReport.Status.GAP
                        ? null
                        : AdviceValidator.groundedDraft(result.draft(), evidence);
        return new Resolution(fact, result.status(), assessment, draft);
    }

    private MatchRun requireCurrent(String owner, String caseId, String runId) {
        var run = runs.find(owner, caseId, runId);
        if (run.status() != MatchRun.Status.COMPLETED || run.report() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先完成岗位匹配。");
        }
        var materials = cases.find(owner, caseId);
        if (materials.resume() == null
                || materials.job() == null
                || !run.resumeVersionId().equals(materials.resume().id())
                || !run.jobSnapshotId().equals(materials.job().id())) {
            throw MatchRunStore.materialsChanged();
        }
        return run;
    }

    private Optional<Document> stored(String runId) {
        return jdbc
                .query(
                        "SELECT revision, report_json FROM match_advice WHERE run_id = ?",
                        (row, index) ->
                                new Document(
                                        row.getInt("revision"),
                                        decode(row.getString("report_json"))),
                        runId)
                .stream()
                .findFirst();
    }

    private static <T> T checked(Supplier<T> operation) {
        try {
            return operation.get();
        } catch (MatchOutputException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, invalid.getMessage());
        }
    }

    private String encode(AdviceReport report) {
        try {
            return json.writeValueAsString(report);
        } catch (JsonProcessingException failed) {
            throw new IllegalStateException("Cannot store resume advice", failed);
        }
    }

    private AdviceReport decode(String value) {
        try {
            return json.readValue(value, AdviceReport.class);
        } catch (JsonProcessingException failed) {
            throw new IllegalStateException("Cannot read resume advice", failed);
        }
    }

    private static MatchOutputException invalidAssessment() {
        return new MatchOutputException("模型未能根据已确认的事实更新建议，请重试。");
    }

    private static ResponseStatusException changed() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "建议已更新，请重新读取后再确认。");
    }

    record Document(int revision, AdviceReport report) {}
}
