package com.resumeagent.match;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.resumeagent.match.MatchRun.Event;
import com.resumeagent.match.MatchRun.Mode;
import com.resumeagent.match.MatchRun.Status;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Repository
class MatchRunStore {

    private static final String SCOPED_RUNS =
            """
            SELECT r.*, COALESCE(m.mode, 'OFFLINE') AS mode
            FROM match_runs r JOIN workbench_cases c ON c.id = r.case_id
            LEFT JOIN match_run_modes m ON m.run_id = r.id
            WHERE c.owner_id = ? AND c.id = ?
            """;
    private static final String ACTIVE_INPUTS =
            """
            AND r.resume_version_id = c.active_resume_id
            AND r.job_snapshot_id = c.active_job_id
            """;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    MatchRunStore(JdbcTemplate jdbc, TransactionTemplate transactions, ObjectMapper json) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.json = json;
    }

    Started start(String owner, String caseId, String resumeId, String jobId) {
        return transactions.execute(
                transaction -> {
                    String runId = UUID.randomUUID().toString();
                    int inserted =
                            jdbc.update(
                                    """
                                    INSERT INTO match_runs
                                        (id, case_id, resume_version_id, job_snapshot_id, status)
                                    SELECT ?, id, active_resume_id, active_job_id, 'RUNNING'
                                    FROM workbench_cases
                                    WHERE owner_id = ? AND id = ? AND active_resume_id = ? AND active_job_id = ?
                                    ON CONFLICT (case_id, resume_version_id, job_snapshot_id)
                                        WHERE status = 'RUNNING' DO NOTHING
                                    """,
                                    runId,
                                    owner,
                                    caseId,
                                    resumeId,
                                    jobId);
                    if (inserted == 0) {
                        MatchRun existing =
                                jdbc
                                        .query(
                                                SCOPED_RUNS
                                                        + ACTIVE_INPUTS
                                                        + " AND r.resume_version_id = ? AND r.job_snapshot_id = ? AND r.status = 'RUNNING'",
                                                this::readRun,
                                                owner,
                                                caseId,
                                                resumeId,
                                                jobId)
                                        .stream()
                                        .findFirst()
                                        .orElseThrow(MatchRunStore::materialsChanged);
                        if (existing.mode() != Mode.EXTERNAL) {
                            throw new ResponseStatusException(
                                    HttpStatus.CONFLICT, "当前材料正在分析，请等待完成后重试。");
                        }
                        return new Started(existing, false);
                    }
                    jdbc.update(
                            "INSERT INTO match_run_modes (run_id, mode) VALUES (?, 'EXTERNAL')",
                            runId);
                    insertEvent(runId, "run.started", null, null);
                    return new Started(
                            new MatchRun(
                                    runId,
                                    caseId,
                                    resumeId,
                                    jobId,
                                    Mode.EXTERNAL,
                                    Status.RUNNING,
                                    null,
                                    null),
                            true);
                });
    }

    Optional<MatchRun> latest(String owner, String caseId) {
        return jdbc
                .query(
                        SCOPED_RUNS + ACTIVE_INPUTS + " ORDER BY r.rowid DESC LIMIT 1",
                        this::readRun,
                        owner,
                        caseId)
                .stream()
                .findFirst();
    }

    MatchRun find(String owner, String caseId, String runId) {
        return jdbc
                .query(SCOPED_RUNS + " AND r.id = ?", this::readRun, owner, caseId, runId)
                .stream()
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "分析记录不存在。"));
    }

    EventBatch events(String runId, long after) {
        return jdbc.query(
                """
                SELECT r.status, e.id, e.type, e.tool_name, e.message FROM match_runs r
                LEFT JOIN match_run_events e ON e.run_id = r.id AND e.id > ?
                WHERE r.id = ? ORDER BY e.id
                """,
                rows -> {
                    if (!rows.next()) {
                        throw new IllegalStateException("Analysis run no longer exists");
                    }
                    boolean terminal = !Status.RUNNING.name().equals(rows.getString("status"));
                    List<Event> events = new ArrayList<>();
                    do {
                        long id = rows.getLong("id");
                        if (!rows.wasNull()) {
                            events.add(
                                    new Event(
                                            id,
                                            runId,
                                            rows.getString("type"),
                                            rows.getString("tool_name"),
                                            rows.getString("message")));
                        }
                    } while (rows.next());
                    return new EventBatch(events, terminal);
                },
                after,
                runId);
    }

    void toolEvent(String runId, String type, String toolName) {
        jdbc.update(
                """
                INSERT INTO match_run_events (run_id, type, tool_name)
                SELECT id, ?, ? FROM match_runs WHERE id = ? AND status = 'RUNNING'
                """,
                type,
                toolName,
                runId);
    }

    void complete(String runId, MatchReport report) {
        finish(runId, Status.COMPLETED, encodeReport(report), null, "run.completed");
    }

    void fail(String runId, String message) {
        finish(runId, Status.FAILED, null, message, "run.failed");
    }

    void recoverInterruptedRuns() {
        List<String> interrupted =
                jdbc.queryForList(
                        "SELECT id FROM match_runs WHERE status = 'RUNNING'", String.class);
        for (String runId : interrupted) {
            fail(runId, "上次分析因服务重启而中断，可以重新分析。");
        }
    }

    private void finish(String runId, Status status, String report, String message, String type) {
        transactions.executeWithoutResult(
                transaction -> {
                    int updated =
                            jdbc.update(
                                    """
                            UPDATE match_runs SET status = ?, report_json = ?, message = ?
                            WHERE id = ? AND status = 'RUNNING'
                            """,
                                    status.name(),
                                    report,
                                    message,
                                    runId);
                    if (updated != 0) {
                        insertEvent(runId, type, null, message);
                    }
                });
    }

    private void insertEvent(String runId, String type, String toolName, String message) {
        jdbc.update(
                "INSERT INTO match_run_events (run_id, type, tool_name, message) VALUES (?, ?, ?, ?)",
                runId,
                type,
                toolName,
                message);
    }

    private MatchRun readRun(ResultSet row, int index) throws SQLException {
        return new MatchRun(
                row.getString("id"),
                row.getString("case_id"),
                row.getString("resume_version_id"),
                row.getString("job_snapshot_id"),
                Mode.valueOf(row.getString("mode")),
                Status.valueOf(row.getString("status")),
                decodeReport(row.getString("report_json")),
                row.getString("message"));
    }

    private MatchReport decodeReport(String value) {
        try {
            return value == null ? null : json.readValue(value, MatchReport.class);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot read match report", failure);
        }
    }

    private String encodeReport(MatchReport report) {
        try {
            return json.writeValueAsString(report);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot store match report", failure);
        }
    }

    record Started(MatchRun run, boolean created) {}

    record EventBatch(List<Event> events, boolean terminal) {}

    static ResponseStatusException materialsChanged() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "材料已更新，请刷新工作台后再分析。");
    }
}
