package com.resumeagent.casework;

import java.time.Instant;
import java.util.List;

public record CaseSnapshot(String id, ResumeSummary resume, JobSnapshot job, String title) {

    public record ResumeSummary(
            String id, String fileName, String sha256, List<String> coverageWarnings) {}

    public record ResumeBlock(String id, String location, String text, boolean editable) {}

    public record JobSnapshot(
            String id, String text, String sourceUrl, String contentHash, Instant capturedAt) {}
}
