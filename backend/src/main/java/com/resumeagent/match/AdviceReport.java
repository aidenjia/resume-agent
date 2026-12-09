package com.resumeagent.match;

import java.util.List;

public record AdviceReport(
        String summary, List<Focus> focus, List<Strength> strengths, List<Action> actions) {

    public record Focus(String requirementId, String insight) {}

    public record Source(String blockId, String quote) {}

    public record Strength(
            String requirementId, String title, String detail, String placement, Source source) {}

    public enum ActionKind {
        REWRITE,
        CONFIRM,
        GAP
    }

    public record Action(
            String requirementId,
            ActionKind kind,
            String title,
            String target,
            String reason,
            Source source,
            String draft,
            String question,
            Resolution resolution) {

        Action withDraft(String updated) {
            return new Action(
                    requirementId,
                    kind,
                    title,
                    target,
                    reason,
                    source,
                    updated,
                    question,
                    resolution);
        }

        Action withResolution(Resolution updated) {
            return new Action(
                    requirementId, kind, title, target, reason, source, draft, question, updated);
        }
    }

    public record Resolution(
            String fact, MatchReport.Status status, String assessment, String draft) {}
}
