package com.resumeagent.match;

import static com.resumeagent.casework.LocalWorkspace.OWNER_ID;

import com.resumeagent.memory.ConfirmedFactStore;
import com.resumeagent.memory.ConfirmedFactStore.Fact;
import com.resumeagent.memory.ConfirmedFactStore.Source;
import java.util.List;
import java.util.concurrent.Callable;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@RestController
@RequestMapping("/api/memory/facts")
class ConfirmedFactController {
    private final ConfirmedFactStore facts;
    private final AdviceService advice;

    ConfirmedFactController(ConfirmedFactStore facts, AdviceService advice) {
        this.facts = facts;
        this.advice = advice;
    }

    @GetMapping
    Mono<List<Fact>> list() {
        return blocking(() -> facts.list(OWNER_ID));
    }

    @PostMapping(consumes = "application/json")
    Mono<Fact> save(@RequestBody Source source) {
        return blocking(() -> advice.saveFact(OWNER_ID, source));
    }

    @PatchMapping(path = "/{id}", consumes = "application/json")
    Mono<Fact> revise(@PathVariable String id, @RequestBody Revision update) {
        return blocking(() -> facts.revise(OWNER_ID, id, update.version(), update.text()));
    }

    @DeleteMapping("/{id}")
    Mono<Fact> revoke(@PathVariable String id, @RequestParam int version) {
        return blocking(() -> facts.revoke(OWNER_ID, id, version));
    }

    private static <T> Mono<T> blocking(Callable<T> operation) {
        return Mono.fromCallable(operation).subscribeOn(Schedulers.boundedElastic());
    }

    record Revision(String text, int version) {}
}
