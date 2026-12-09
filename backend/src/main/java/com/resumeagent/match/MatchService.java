package com.resumeagent.match;

import com.resumeagent.agent.EvidenceMatchEngine;
import com.resumeagent.agent.MatchEngineEvent;
import com.resumeagent.casework.CaseSnapshot.JobSnapshot;
import com.resumeagent.casework.CaseSnapshot.ResumeBlock;
import com.resumeagent.casework.CaseStore;
import com.resumeagent.match.MatchRun.Event;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@Service
@DependsOnDatabaseInitialization
class MatchService {

    private static final Logger LOGGER = LoggerFactory.getLogger(MatchService.class);
    private static final String FAILED_MESSAGE = "分析未能完成，已保存的材料可用于重试。";

    private final CaseStore cases;
    private final MatchRunStore runs;
    private final EvidenceMatchEngine engine;
    private final Disposable.Composite activeRuns = Disposables.composite();

    MatchService(CaseStore cases, MatchRunStore runs, EvidenceMatchEngine engine) {
        this.cases = cases;
        this.runs = runs;
        this.engine = engine;
    }

    @PostConstruct
    void recoverRuns() {
        runs.recoverInterruptedRuns();
    }

    @PreDestroy
    void stopRuns() {
        activeRuns.dispose();
    }

    MatchRun start(String owner, String caseId, String resumeId, String jobId) {
        var captured = cases.find(owner, caseId);
        var resume = captured.resume();
        var job = captured.job();
        if (resume == null || job == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先上传简历并保存岗位描述。");
        }
        if (!resume.id().equals(resumeId) || !job.id().equals(jobId)) {
            throw MatchRunStore.materialsChanged();
        }
        if (!engine.externalEnabled()) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "请先在页面的模型设置中保存 Base URL、模型名称和 API 密钥。");
        }

        List<ResumeBlock> blocks = cases.blocks(owner, caseId, resumeId);
        var started = runs.start(owner, caseId, resumeId, jobId);
        if (started.created()) {
            execute(started.run().runId(), owner, job, blocks);
        }
        return started.run();
    }

    boolean externalEnabled(String owner, String caseId) {
        cases.find(owner, caseId);
        return engine.externalEnabled();
    }

    Optional<MatchRun> latest(String owner, String caseId) {
        cases.find(owner, caseId);
        return runs.latest(owner, caseId);
    }

    MatchRun find(String owner, String caseId, String runId) {
        return runs.find(owner, caseId, runId);
    }

    Flux<Event> events(String runId, long after) {
        // Each subscription has its own replay cursor. SQLite returns the event batch and
        // terminal state from the same query so a client cannot miss the final event.
        return Flux.defer(
                () -> {
                    long[] cursor = {after};
                    return Flux.interval(Duration.ZERO, Duration.ofMillis(250))
                            .onBackpressureDrop()
                            .concatMap(
                                    tick ->
                                            Mono.fromCallable(
                                                            () -> {
                                                                var batch =
                                                                        runs.events(
                                                                                runId, cursor[0]);
                                                                if (!batch.events().isEmpty()) {
                                                                    cursor[0] =
                                                                            batch.events()
                                                                                    .getLast()
                                                                                    .id();
                                                                }
                                                                return batch;
                                                            })
                                                    .subscribeOn(Schedulers.boundedElastic()),
                                    1)
                            .takeUntil(MatchRunStore.EventBatch::terminal)
                            .concatMapIterable(MatchRunStore.EventBatch::events);
                });
    }

    private void execute(String runId, String owner, JobSnapshot job, List<ResumeBlock> blocks) {
        Disposable.Swap task = Disposables.swap();
        if (!activeRuns.add(task)) {
            return;
        }
        task.update(
                engine.match(owner, runId, job, blocks)
                        .subscribeOn(Schedulers.boundedElastic())
                        .take(Duration.ofSeconds(120))
                        .publishOn(Schedulers.boundedElastic())
                        .doOnNext(event -> persist(runId, event))
                        .takeUntil(MatchEngineEvent.Finished.class::isInstance)
                        .then(Mono.fromRunnable(() -> runs.fail(runId, FAILED_MESSAGE)))
                        .onErrorResume(
                                failure -> {
                                    String message =
                                            switch (failure) {
                                                case MatchInputException input ->
                                                        input.getMessage();
                                                case MatchOutputException output ->
                                                        output.getMessage();
                                                default -> FAILED_MESSAGE;
                                            };
                                    LOGGER.warn(
                                            "Match run {} failed ({}): {}",
                                            runId,
                                            failure.getClass().getSimpleName(),
                                            message);
                                    return Mono.fromRunnable(() -> runs.fail(runId, message));
                                })
                        .doFinally(signal -> activeRuns.remove(task))
                        .subscribe(
                                unused -> {},
                                failure ->
                                        LOGGER.error(
                                                "Unable to persist match run {} ({})",
                                                runId,
                                                failure.getClass().getSimpleName())));
    }

    private void persist(String runId, MatchEngineEvent event) {
        switch (event) {
            case MatchEngineEvent.ToolStarted started ->
                    runs.toolEvent(runId, "tool.started", started.toolName());
            case MatchEngineEvent.ToolCompleted completed ->
                    runs.toolEvent(runId, "tool.completed", completed.toolName());
            case MatchEngineEvent.Finished finished -> runs.complete(runId, finished.report());
        }
    }
}
