package com.resumeagent.match;

import java.util.List;

public record MatchReport(List<Item> items) {

    public MatchReport {
        items = List.copyOf(items);
    }

    public enum Kind {
        HARD,
        CORE,
        BONUS
    }

    public enum Status {
        DIRECT,
        TRANSFERABLE,
        UNKNOWN,
        GAP
    }

    public record Requirement(String id, Kind kind, int start, int end, String text) {}

    public record Item(
            Requirement requirement, Status status, List<String> evidenceIds, String explanation) {

        public Item {
            evidenceIds = List.copyOf(evidenceIds);
        }
    }
}
