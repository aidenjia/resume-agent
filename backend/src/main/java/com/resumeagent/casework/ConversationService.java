package com.resumeagent.casework;

import com.resumeagent.agent.ConversationModel;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
class ConversationService {
    private static final int CONTEXT_TURNS = 8;
    private static final String TURNS =
            """
            SELECT id, question, answer, number FROM conversation_turns WHERE case_id = ?
            """;

    private final CaseStore cases;
    private final ConversationModel model;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    ConversationService(
            CaseStore cases,
            ConversationModel model,
            JdbcTemplate jdbc,
            TransactionTemplate transactions) {
        this.cases = cases;
        this.model = model;
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    List<Turn> history(String owner, String caseId) {
        cases.find(owner, caseId);
        return queryTurns(TURNS + " ORDER BY number", caseId);
    }

    Turn send(String owner, String caseId, String id, String text) {
        var workbench = cases.find(owner, caseId);
        String question = text == null ? "" : text.strip();
        if (question.isBlank() || question.length() > 4000 || !validId(id)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入 1 至 4000 字的消息。");
        }
        Turn previous = existing(caseId, id, question);
        if (previous != null) return previous;

        var recent = queryTurns(TURNS + " ORDER BY number DESC LIMIT ?", caseId, CONTEXT_TURNS);
        int nextNumber = recent.isEmpty() ? 1 : recent.getFirst().number() + 1;
        var history =
                recent.reversed().stream()
                        .map(turn -> new ConversationModel.Exchange(turn.question(), turn.answer()))
                        .toList();
        var blocks =
                workbench.resume() == null
                        ? List.<CaseSnapshot.ResumeBlock>of()
                        : cases.blocks(owner, caseId, workbench.resume().id());
        String job = workbench.job() == null ? "" : workbench.job().text();
        String answer = model.reply(job, blocks, history, question);
        var turn = new Turn(id, question, answer, nextNumber);

        return transactions.execute(
                status -> {
                    int inserted =
                            jdbc.update(
                                    """
                    INSERT INTO conversation_turns (case_id, number, id, question, answer)
                    SELECT id, ?, ?, ?, ? FROM workbench_cases
                    WHERE id = ? AND owner_id = ? AND active_resume_id IS ? AND active_job_id IS ?
                    ON CONFLICT DO NOTHING
                    """,
                                    nextNumber,
                                    id,
                                    question,
                                    answer,
                                    caseId,
                                    owner,
                                    workbench.resume() == null ? null : workbench.resume().id(),
                                    workbench.job() == null ? null : workbench.job().id());
                    if (inserted == 0) {
                        Turn completed = existing(caseId, id, question);
                        if (completed != null) return completed;
                        throw new ResponseStatusException(
                                HttpStatus.CONFLICT, "对话或材料已更新，请重新加载后再发送。");
                    }
                    jdbc.update(
                            "UPDATE workbench_cases SET updated_at = ? WHERE id = ?",
                            System.currentTimeMillis(),
                            caseId);
                    return turn;
                });
    }

    private Turn existing(String caseId, String id, String text) {
        Turn turn = queryTurns(TURNS + " AND id = ?", caseId, id).stream().findFirst().orElse(null);
        if (turn != null && !turn.question().equals(text)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "这条消息已发送，请重新输入。");
        }
        return turn;
    }

    private List<Turn> queryTurns(String sql, Object... args) {
        return jdbc.query(
                sql,
                (row, index) ->
                        new Turn(
                                row.getString("id"),
                                row.getString("question"),
                                row.getString("answer"),
                                row.getInt("number")),
                args);
    }

    private static boolean validId(String id) {
        if (id == null || id.length() != 36) return false;
        try {
            return UUID.fromString(id).toString().equals(id);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    record Turn(String id, String question, String answer, int number) {}
}
