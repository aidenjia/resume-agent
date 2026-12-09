package com.resumeagent.match;

import static com.resumeagent.casework.LocalWorkspace.OWNER_ID;

import com.resumeagent.match.WordVersionService.ApplyRequest;
import com.resumeagent.match.WordVersionService.Version;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@RestController
@RequestMapping("/api/cases/{caseId}")
class WordVersionController {
    private static final MediaType DOCX =
            MediaType.parseMediaType(
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document");
    private final WordVersionService versions;

    WordVersionController(WordVersionService versions) {
        this.versions = versions;
    }

    @PostMapping(path = "/apply", consumes = MediaType.APPLICATION_JSON_VALUE)
    Mono<Version> apply(@PathVariable String caseId, @RequestBody ApplyRequest request) {
        return Mono.fromCallable(() -> versions.apply(OWNER_ID, caseId, request))
                .subscribeOn(Schedulers.boundedElastic());
    }

    @GetMapping("/versions")
    Mono<List<Version>> list(@PathVariable String caseId) {
        return Mono.fromCallable(() -> versions.list(OWNER_ID, caseId))
                .subscribeOn(Schedulers.boundedElastic());
    }

    @GetMapping("/versions/{versionId}")
    Mono<Version> find(@PathVariable String caseId, @PathVariable String versionId) {
        return Mono.fromCallable(() -> versions.find(OWNER_ID, caseId, versionId))
                .subscribeOn(Schedulers.boundedElastic());
    }

    @GetMapping("/versions/{versionId}/file")
    Mono<ResponseEntity<byte[]>> download(
            @PathVariable String caseId, @PathVariable String versionId) {
        return Mono.fromCallable(
                        () -> {
                            var file = versions.download(OWNER_ID, caseId, versionId);
                            var disposition =
                                    ContentDisposition.attachment()
                                            .filename(file.fileName(), StandardCharsets.UTF_8)
                                            .build();
                            return ResponseEntity.ok()
                                    .contentType(DOCX)
                                    .cacheControl(CacheControl.noStore())
                                    .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                                    .body(file.bytes());
                        })
                .subscribeOn(Schedulers.boundedElastic());
    }
}
