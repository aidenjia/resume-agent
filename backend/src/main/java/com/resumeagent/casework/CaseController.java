package com.resumeagent.casework;

import static com.resumeagent.casework.LocalWorkspace.OWNER_ID;

import com.resumeagent.casework.CaseSnapshot.JobSnapshot;
import com.resumeagent.casework.CaseSnapshot.ResumeBlock;
import com.resumeagent.casework.CaseSnapshot.ResumeSummary;
import com.resumeagent.job.JobSnapshotService;
import com.resumeagent.resume.ResumePreviewService;
import com.resumeagent.resume.ResumeService;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@RestController
@RequestMapping("/api/cases")
class CaseController {

    private static final int MAX_RESUME_BYTES = 10 * 1024 * 1024;
    private static final MediaType DOCX =
            MediaType.parseMediaType(
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document");

    private final CaseStore cases;
    private final ResumeService resumes;
    private final JobSnapshotService jobs;
    private final ResumePreviewService previews;

    CaseController(
            CaseStore cases,
            ResumeService resumes,
            JobSnapshotService jobs,
            ResumePreviewService previews) {
        this.cases = cases;
        this.resumes = resumes;
        this.jobs = jobs;
        this.previews = previews;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Mono<CaseSnapshot> create() {
        return blocking(() -> cases.create(OWNER_ID));
    }

    @GetMapping
    Mono<List<CaseSnapshot>> list() {
        return blocking(() -> cases.list(OWNER_ID));
    }

    @GetMapping("/{caseId}")
    Mono<CaseSnapshot> find(@PathVariable String caseId) {
        return blocking(() -> cases.find(OWNER_ID, caseId));
    }

    @PostMapping(path = "/{caseId}/resumes", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    Mono<ResumeSummary> upload(@PathVariable String caseId, @RequestPart("file") FilePart file) {
        String fileName = file.filename().replace('\\', '/');
        fileName = fileName.substring(fileName.lastIndexOf('/') + 1);
        String normalizedName = fileName.toLowerCase(Locale.ROOT);
        if (!normalizedName.endsWith(".docx") && !normalizedName.endsWith(".pdf")) {
            throw new ResponseStatusException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE, "请上传 PDF 或 DOCX 格式的简历。");
        }
        if (fileName.length() > 255 || fileName.codePoints().anyMatch(Character::isISOControl)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请缩短或重命名简历文件名后再上传。");
        }
        String displayName = fileName;
        Mono<byte[]> content =
                DataBufferUtils.join(file.content(), MAX_RESUME_BYTES)
                        .map(CaseController::copyAndRelease)
                        .defaultIfEmpty(new byte[0]);
        return content.flatMap(
                bytes -> blocking(() -> resumes.upload(OWNER_ID, caseId, displayName, bytes)));
    }

    @GetMapping("/{caseId}/resumes/{versionId}/blocks")
    Mono<List<ResumeBlock>> blocks(@PathVariable String caseId, @PathVariable String versionId) {
        return blocking(() -> cases.blocks(OWNER_ID, caseId, versionId));
    }

    @GetMapping("/{caseId}/resumes/{versionId}/file")
    Mono<ResponseEntity<byte[]>> original(
            @PathVariable String caseId, @PathVariable String versionId) {
        return blocking(
                () -> {
                    var resume = cases.resume(OWNER_ID, caseId, versionId);
                    var type = ResumeService.isPdf(resume) ? MediaType.APPLICATION_PDF : DOCX;
                    return resumeFile(
                            resumes.readOriginal(resume),
                            type,
                            ContentDisposition.attachment(),
                            resume.fileName());
                });
    }

    @GetMapping("/{caseId}/resumes/{versionId}/preview")
    Mono<ResponseEntity<byte[]>> preview(
            @PathVariable String caseId, @PathVariable String versionId) {
        return blocking(
                () -> {
                    var resume = cases.resume(OWNER_ID, caseId, versionId);
                    byte[] original = resumes.readOriginal(resume);
                    boolean pdf = ResumeService.isPdf(resume);
                    String name =
                            pdf
                                    ? resume.fileName()
                                    : resume.fileName().substring(0, resume.fileName().length() - 5)
                                            + ".pdf";
                    return resumeFile(
                            pdf ? original : previews.renderDocx(original),
                            MediaType.APPLICATION_PDF,
                            ContentDisposition.inline(),
                            name);
                });
    }

    private static ResponseEntity<byte[]> resumeFile(
            byte[] bytes, MediaType type, ContentDisposition.Builder disposition, String name) {
        return ResponseEntity.ok()
                .contentType(type)
                .cacheControl(CacheControl.noStore())
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        disposition.filename(name, StandardCharsets.UTF_8).build().toString())
                .body(bytes);
    }

    @PutMapping(path = "/{caseId}/job", consumes = MediaType.APPLICATION_JSON_VALUE)
    Mono<JobSnapshot> saveJob(@PathVariable String caseId, @RequestBody JobInput job) {
        return blocking(() -> jobs.save(OWNER_ID, caseId, job.text(), job.sourceUrl()));
    }

    @ExceptionHandler(DataBufferLimitException.class)
    ProblemDetail tooLarge() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.PAYLOAD_TOO_LARGE, "提交的内容超过大小限制。");
    }

    private static byte[] copyAndRelease(DataBuffer buffer) {
        try {
            byte[] bytes = new byte[buffer.readableByteCount()];
            buffer.read(bytes);
            return bytes;
        } finally {
            DataBufferUtils.release(buffer);
        }
    }

    private static <T> Mono<T> blocking(Callable<T> operation) {
        return Mono.fromCallable(operation).subscribeOn(Schedulers.boundedElastic());
    }

    record JobInput(String text, String sourceUrl) {}
}
