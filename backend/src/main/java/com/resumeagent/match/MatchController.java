package com.resumeagent.match;

import static com.resumeagent.casework.LocalWorkspace.OWNER_ID;

import com.resumeagent.match.AdviceReport.ActionKind;
import com.resumeagent.match.MatchRun.Event;
import com.resumeagent.match.MatchRun.Mode;
import java.util.List;
import java.util.concurrent.Callable;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@RestController
@RequestMapping("/api/cases/{caseId}")
class MatchController {

    private final MatchService matches;
    private final AdviceService advice;
    private final AdviceReviewService reviews;

    MatchController(MatchService matches, AdviceService advice, AdviceReviewService reviews) {
        this.matches = matches;
        this.advice = advice;
        this.reviews = reviews;
    }

    @PostMapping(path = "/analyses", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.ACCEPTED)
    Mono<MatchRun> start(@PathVariable String caseId, @RequestBody Inputs inputs) {
        if (inputs.mode() == Mode.OFFLINE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "岗位匹配使用外部模型。");
        }
        return blocking(
                () ->
                        matches.start(
                                OWNER_ID,
                                caseId,
                                inputs.resumeVersionId(),
                                inputs.jobSnapshotId()));
    }

    @GetMapping("/analysis-settings")
    Mono<AnalysisSettings> settings(@PathVariable String caseId) {
        return blocking(() -> new AnalysisSettings(matches.externalEnabled(OWNER_ID, caseId)));
    }

    @GetMapping("/analyses")
    Mono<ResponseEntity<MatchRun>> latest(@PathVariable String caseId) {
        return blocking(
                () ->
                        matches.latest(OWNER_ID, caseId)
                                .map(ResponseEntity::ok)
                                .orElseGet(() -> ResponseEntity.noContent().build()));
    }

    @GetMapping("/runs/{runId}")
    Mono<MatchRun> find(@PathVariable String caseId, @PathVariable String runId) {
        return blocking(() -> matches.find(OWNER_ID, caseId, runId));
    }

    @GetMapping("/runs/{runId}/advice")
    Mono<ResponseEntity<AdviceService.Document>> advice(
            @PathVariable String caseId, @PathVariable String runId) {
        return blocking(
                () ->
                        advice.find(OWNER_ID, caseId, runId)
                                .map(ResponseEntity::ok)
                                .orElseGet(() -> ResponseEntity.noContent().build()));
    }

    @PostMapping("/runs/{runId}/advice")
    Mono<AdviceService.Document> generateAdvice(
            @PathVariable String caseId, @PathVariable String runId) {
        return blocking(() -> advice.generate(OWNER_ID, caseId, runId));
    }

    @PutMapping(
            path = "/runs/{runId}/advice/{requirementId}",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    Mono<AdviceService.Document> confirmAdvice(
            @PathVariable String caseId,
            @PathVariable String runId,
            @PathVariable String requirementId,
            @RequestBody ConfirmedFact input) {
        return blocking(
                () ->
                        advice.confirm(
                                OWNER_ID,
                                caseId,
                                runId,
                                requirementId,
                                input.fact(),
                                input.revision()));
    }

    @GetMapping("/runs/{runId}/advice/reviews")
    Mono<List<AdviceReviewService.Review>> listReviews(
            @PathVariable String caseId, @PathVariable String runId) {
        return blocking(() -> reviews.list(OWNER_ID, caseId, runId));
    }

    @PutMapping(
            path = "/runs/{runId}/advice/reviews/{requirementId}/{kind}",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    Mono<AdviceReviewService.Review> saveReview(
            @PathVariable String caseId,
            @PathVariable String runId,
            @PathVariable String requirementId,
            @PathVariable ActionKind kind,
            @RequestBody AdviceReviewService.Change change) {
        return blocking(() -> reviews.save(OWNER_ID, caseId, runId, requirementId, kind, change));
    }

    @GetMapping(path = "/runs/{runId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    Mono<ResponseEntity<Flux<ServerSentEvent<Event>>>> events(
            @PathVariable String caseId,
            @PathVariable String runId,
            @RequestHeader(name = "Last-Event-ID", defaultValue = "0") long after) {
        if (after < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "事件位置无效。");
        }
        return blocking(
                () -> {
                    matches.find(OWNER_ID, caseId, runId);
                    return ResponseEntity.ok()
                            .contentType(MediaType.TEXT_EVENT_STREAM)
                            .body(matches.events(runId, after).map(MatchController::toSse));
                });
    }

    private static ServerSentEvent<Event> toSse(Event event) {
        return ServerSentEvent.builder(event)
                .id(Long.toString(event.id()))
                .event(event.type())
                .build();
    }

    private static <T> Mono<T> blocking(Callable<T> operation) {
        return Mono.fromCallable(operation).subscribeOn(Schedulers.boundedElastic());
    }

    record Inputs(String resumeVersionId, String jobSnapshotId, Mode mode) {}

    record AnalysisSettings(boolean externalEnabled) {}

    record ConfirmedFact(String fact, int revision) {}
}
