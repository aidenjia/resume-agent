package com.resumeagent.casework;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.resumeagent.casework.CaseSnapshot.JobSnapshot;
import com.resumeagent.casework.CaseSnapshot.ResumeBlock;
import com.resumeagent.casework.CaseSnapshot.ResumeSummary;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

@Repository
public class CaseStore {

    private static final String SNAPSHOTS =
            """
            SELECT c.id, r.summary_json, j.snapshot_json,
                   (SELECT substr(t.question, 1, 90) FROM conversation_turns t
                    WHERE t.case_id = c.id AND t.number = 1) AS conversation_title
            FROM workbench_cases c
            LEFT JOIN resume_versions r ON r.id = c.active_resume_id AND r.case_id = c.id
            LEFT JOIN job_snapshots j ON j.id = c.active_job_id AND j.case_id = c.id
            WHERE c.owner_id = ?
            """;
    private static final TypeReference<List<ResumeBlock>> BLOCKS_TYPE = new TypeReference<>() {};

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    public CaseStore(JdbcTemplate jdbc, TransactionTemplate transactions, ObjectMapper json) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.json = json;
    }

    public CaseSnapshot create(String owner) {
        String id = UUID.randomUUID().toString();
        jdbc.update(
                "INSERT INTO workbench_cases (id, owner_id, updated_at) VALUES (?, ?, ?)",
                id,
                owner,
                System.currentTimeMillis());
        return new CaseSnapshot(id, null, null, null);
    }

    public List<CaseSnapshot> list(String owner) {
        return jdbc.query(
                SNAPSHOTS + " ORDER BY c.updated_at DESC, c.rowid DESC", this::readSnapshot, owner);
    }

    public CaseSnapshot find(String owner, String caseId) {
        return jdbc.query(SNAPSHOTS + " AND c.id = ?", this::readSnapshot, owner, caseId).stream()
                .findFirst()
                .orElseThrow(CaseNotFoundException::new);
    }

    public List<ResumeBlock> blocks(String owner, String caseId, String versionId) {
        return jdbc
                .query(
                        """
                        SELECT r.blocks_json
                        FROM resume_versions r JOIN workbench_cases c ON c.id = r.case_id
                        WHERE c.owner_id = ? AND c.id = ? AND r.id = ?
                        """,
                        (result, row) -> readBlocks(result.getString("blocks_json")),
                        owner,
                        caseId,
                        versionId)
                .stream()
                .findFirst()
                .orElseThrow(CaseNotFoundException::new);
    }

    public ResumeSummary resume(String owner, String caseId, String versionId) {
        return jdbc
                .query(
                        """
                        SELECT r.summary_json FROM resume_versions r
                        JOIN workbench_cases c ON c.id = r.case_id
                        WHERE c.owner_id = ? AND c.id = ? AND r.id = ?
                        """,
                        (row, index) ->
                                readJson(row.getString("summary_json"), ResumeSummary.class),
                        owner,
                        caseId,
                        versionId)
                .stream()
                .findFirst()
                .orElseThrow(CaseNotFoundException::new);
    }

    public List<String> resumeArtifactIds() {
        return jdbc.queryForList("SELECT id FROM resume_versions", String.class);
    }

    public void addResume(
            String owner, String caseId, ResumeSummary summary, List<ResumeBlock> blocks) {
        String metadata = writeJson(summary);
        String content = writeJson(blocks);
        transactions.executeWithoutResult(
                status -> {
                    int changed =
                            jdbc.update(
                                    """
                            UPDATE workbench_cases SET active_resume_id = ?, updated_at = ?
                            WHERE id = ? AND owner_id = ?
                            """,
                                    summary.id(),
                                    System.currentTimeMillis(),
                                    caseId,
                                    owner);
                    if (changed == 0) {
                        throw new CaseNotFoundException();
                    }
                    jdbc.update(
                            """
                            INSERT INTO resume_versions (id, case_id, summary_json, blocks_json)
                            VALUES (?, ?, ?, ?)
                            """,
                            summary.id(),
                            caseId,
                            metadata,
                            content);
                });
    }

    public void addJob(String owner, String caseId, JobSnapshot snapshot) {
        String metadata = writeJson(snapshot);
        transactions.executeWithoutResult(
                status -> {
                    int changed =
                            jdbc.update(
                                    """
                            UPDATE workbench_cases SET active_job_id = ?, updated_at = ?
                            WHERE id = ? AND owner_id = ?
                            """,
                                    snapshot.id(),
                                    System.currentTimeMillis(),
                                    caseId,
                                    owner);
                    if (changed == 0) {
                        throw new CaseNotFoundException();
                    }
                    jdbc.update(
                            "INSERT INTO job_snapshots (id, case_id, snapshot_json) VALUES (?, ?, ?)",
                            snapshot.id(),
                            caseId,
                            metadata);
                });
    }

    private CaseSnapshot readSnapshot(ResultSet result, int row) throws SQLException {
        return new CaseSnapshot(
                result.getString("id"),
                readJson(result.getString("summary_json"), ResumeSummary.class),
                readJson(result.getString("snapshot_json"), JobSnapshot.class),
                result.getString("conversation_title"));
    }

    private <T> T readJson(String value, Class<T> type) {
        try {
            return value == null ? null : json.readValue(value, type);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot read workbench data", failure);
        }
    }

    private List<ResumeBlock> readBlocks(String value) {
        try {
            return json.readValue(value, BLOCKS_TYPE);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot read resume blocks", failure);
        }
    }

    private String writeJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot encode workbench data", failure);
        }
    }
}
