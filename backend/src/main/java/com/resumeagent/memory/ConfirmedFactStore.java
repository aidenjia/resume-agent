package com.resumeagent.memory;

import com.resumeagent.casework.CaseSnapshot.ResumeBlock;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.web.server.ResponseStatusException;

@Repository
@DependsOnDatabaseInitialization
public class ConfirmedFactStore {
    private static final String PREFIX = "fact:";
    private static final Pattern TERMS = Pattern.compile("[a-z][a-z0-9+#.]*|\\p{IsHan}+");
    private static final Set<String> GENERIC =
            Set.of(
                    "with",
                    "and",
                    "for",
                    "experience",
                    "熟悉",
                    "精通",
                    "掌握",
                    "负责",
                    "参与",
                    "相关",
                    "工作",
                    "经验",
                    "开发",
                    "要求",
                    "能力",
                    "以上",
                    "熟练");
    private final JdbcTemplate jdbc;

    public ConfirmedFactStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Source(String caseId, String runId, String requirementId, int adviceRevision) {}

    public record Fact(
            String id,
            Source source,
            String requirementText,
            String sourceText,
            String text,
            int version,
            boolean revoked) {
        public String evidenceId() {
            return PREFIX + id + ":" + version;
        }

        public ResumeBlock toEvidence() {
            return new ResumeBlock(evidenceId(), "已确认事实", text, false);
        }
    }

    public static boolean isEvidence(String id) {
        return id != null && id.startsWith(PREFIX);
    }

    public Fact save(String owner, Source source, String text, String requirementText) {
        String confirmed = checked(text);
        jdbc.update(
                """
                INSERT INTO confirmed_facts
                (id, owner_id, source_case_id, source_run_id, source_requirement_id,
                 source_advice_revision, source_requirement_text, source_text, text, version, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)
                ON CONFLICT (owner_id, source_case_id, source_run_id, source_requirement_id) DO NOTHING
                """,
                UUID.randomUUID().toString(),
                owner,
                source.caseId(),
                source.runId(),
                source.requirementId(),
                source.adviceRevision(),
                requirementText,
                confirmed,
                confirmed,
                System.currentTimeMillis());
        return jdbc.query(
                        """
                        SELECT * FROM confirmed_facts WHERE owner_id = ?
                        AND source_case_id = ? AND source_run_id = ? AND source_requirement_id = ?
                        """,
                        this::read,
                        owner,
                        source.caseId(),
                        source.runId(),
                        source.requirementId())
                .getFirst();
    }

    public List<Fact> list(String owner) {
        return jdbc.query(
                "SELECT * FROM confirmed_facts WHERE owner_id = ? ORDER BY revoked, updated_at DESC, id",
                this::read,
                owner);
    }

    public Fact revise(String owner, String id, int version, String text) {
        return change(owner, id, version, checked(text), false);
    }

    public Fact revoke(String owner, String id, int version) {
        return change(owner, id, version, null, true);
    }

    private Fact change(String owner, String id, int version, String text, boolean revoke) {
        var updated =
                jdbc.query(
                        """
                        UPDATE confirmed_facts
                        SET text = COALESCE(?, text), revoked = ?, version = version + 1, updated_at = ?
                        WHERE owner_id = ? AND id = ? AND version = ? AND revoked = 0
                        RETURNING *
                        """,
                        this::read,
                        text,
                        revoke ? 1 : 0,
                        System.currentTimeMillis(),
                        owner,
                        id,
                        version);
        if (!updated.isEmpty()) return updated.getFirst();
        Integer count =
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM confirmed_facts WHERE owner_id = ? AND id = ?",
                        Integer.class,
                        owner,
                        id);
        if (count == null || count == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到该长期事实。");
        }
        throw new ResponseStatusException(HttpStatus.CONFLICT, "长期事实已修改或撤回，请刷新后重试。");
    }

    public List<Fact> active(String owner) {
        return jdbc.query(
                "SELECT * FROM confirmed_facts WHERE owner_id = ? AND revoked = 0 ORDER BY updated_at DESC, id",
                this::read,
                owner);
    }

    public List<Fact> activeByEvidenceIds(String owner, Collection<String> ids) {
        if (ids.isEmpty()) return List.of();
        return active(owner).stream().filter(fact -> ids.contains(fact.evidenceId())).toList();
    }

    public List<Fact> findRelevant(String owner, String requirement) {
        return relevant(active(owner), requirement);
    }

    public static List<Fact> relevant(List<Fact> candidates, String requirement) {
        var terms = terms(requirement);
        record Scored(Fact fact, long score) {}
        return candidates.stream()
                .map(
                        fact ->
                                new Scored(
                                        fact,
                                        terms(fact.text()).stream()
                                                .filter(terms::contains)
                                                .count()))
                .filter(entry -> entry.score() > 0)
                .sorted(Comparator.comparingLong(Scored::score).reversed())
                .limit(3)
                .map(Scored::fact)
                .toList();
    }

    private static Set<String> terms(String value) {
        var words = new HashSet<String>();
        var matches = TERMS.matcher(value.toLowerCase(Locale.ROOT));
        while (matches.find()) {
            String token = matches.group();
            if (Character.UnicodeScript.of(token.codePointAt(0)) == Character.UnicodeScript.HAN) {
                int[] chars = token.codePoints().toArray();
                for (int i = 0; i + 1 < chars.length; i++) words.add(new String(chars, i, 2));
            } else if (token.length() > 1) {
                words.add(token.replaceFirst("\\.+$", ""));
            }
        }
        words.removeAll(GENERIC);
        return words;
    }

    private Fact read(ResultSet row, int index) throws SQLException {
        return new Fact(
                row.getString("id"),
                new Source(
                        row.getString("source_case_id"),
                        row.getString("source_run_id"),
                        row.getString("source_requirement_id"),
                        row.getInt("source_advice_revision")),
                row.getString("source_requirement_text"),
                row.getString("source_text"),
                row.getString("text"),
                row.getInt("version"),
                row.getInt("revoked") != 0);
    }

    private static String checked(String text) {
        if (text == null || text.isBlank() || text.strip().length() > 1500) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "事实须包含 1 到 1500 个字符。");
        }
        return text.strip();
    }
}
