package com.resumeagent.agent;

import com.resumeagent.match.MatchReport;

public sealed interface MatchEngineEvent {

    record ToolStarted(String toolName) implements MatchEngineEvent {}

    record ToolCompleted(String toolName) implements MatchEngineEvent {}

    record Finished(MatchReport report) implements MatchEngineEvent {}
}
