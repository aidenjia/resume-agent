package com.resumeagent.match;

public record MatchRun(
        String runId,
        String caseId,
        String resumeVersionId,
        String jobSnapshotId,
        Mode mode,
        Status status,
        MatchReport report,
        String message) {

    public enum Status {
        RUNNING,
        COMPLETED,
        FAILED
    }

    public enum Mode {
        OFFLINE,
        EXTERNAL
    }

    public record Event(long id, String runId, String type, String toolName, String message) {}
}
