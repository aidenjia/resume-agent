package com.resumeagent.casework;

import static com.resumeagent.casework.LocalWorkspace.OWNER_ID;

import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@RestController
@RequestMapping("/api/cases/{caseId}/conversation")
class ConversationController {
    private final ConversationService conversations;

    ConversationController(ConversationService conversations) {
        this.conversations = conversations;
    }

    @GetMapping
    Mono<List<ConversationService.Turn>> history(@PathVariable String caseId) {
        return Mono.fromCallable(() -> conversations.history(OWNER_ID, caseId))
                .subscribeOn(Schedulers.boundedElastic());
    }

    @PostMapping
    Mono<ConversationService.Turn> send(@PathVariable String caseId, @RequestBody Input input) {
        return Mono.fromCallable(
                        () -> conversations.send(OWNER_ID, caseId, input.id(), input.text()))
                .subscribeOn(Schedulers.boundedElastic());
    }

    record Input(String id, String text) {}
}
