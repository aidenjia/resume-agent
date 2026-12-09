package com.resumeagent.job;

import com.resumeagent.casework.CaseSnapshot.JobSnapshot;
import com.resumeagent.casework.CaseStore;
import com.resumeagent.casework.ContentHash;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class JobSnapshotService {

    private final CaseStore cases;

    public JobSnapshotService(CaseStore cases) {
        this.cases = cases;
    }

    public JobSnapshot save(String owner, String caseId, String text, String sourceUrl) {
        if (text == null || text.isBlank() || text.length() > 50_000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入不超过 50,000 字的岗位描述。");
        }
        JobSnapshot snapshot =
                new JobSnapshot(
                        UUID.randomUUID().toString(),
                        text,
                        validatedSource(sourceUrl),
                        ContentHash.sha256(text.getBytes(StandardCharsets.UTF_8)),
                        Instant.now());
        cases.addJob(owner, caseId, snapshot);
        return snapshot;
    }

    private static String validatedSource(String sourceUrl) {
        if (sourceUrl == null || sourceUrl.isBlank()) {
            return null;
        }
        String value = sourceUrl.strip();
        try {
            URI uri = new URI(value);
            if (value.length() <= 2048
                    && ("https".equalsIgnoreCase(uri.getScheme())
                            || "http".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null
                    && uri.getUserInfo() == null) {
                return value;
            }
        } catch (URISyntaxException ignored) {
            // Report the same validation error without echoing the supplied URL.
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入有效的 HTTP 或 HTTPS 岗位链接。");
    }
}
