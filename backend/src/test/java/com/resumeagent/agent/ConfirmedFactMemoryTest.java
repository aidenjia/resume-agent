package com.resumeagent.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.resumeagent.memory.ConfirmedFactStore;
import com.resumeagent.memory.ConfirmedFactStore.Source;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.web.server.ResponseStatusException;
import org.sqlite.SQLiteDataSource;

class ConfirmedFactMemoryTest {
    @TempDir Path directory;

    @Test
    void savesExplicitFactsAndRetrievesOnlyTheActiveVersionForTheOwner() {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + directory.resolve("facts.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/010-confirmed-facts.sql"))
                .execute(source);
        var store = new ConfirmedFactStore(new JdbcTemplate(source));
        var origin = new Source("case-a", "run-a", "R1", 2);
        assertThat(store.findRelevant("alice", "熟悉 Redis 缓存")).isEmpty();
        var fact = store.save("alice", origin, "负责 Redis 缓存", "需要缓存开发经验");
        assertThat(store.save("alice", origin, "负责 Redis 缓存", "需要缓存开发经验")).isEqualTo(fact);
        assertThat(
                        new ConfirmedFactStore(new JdbcTemplate(source))
                                .findRelevant("alice", "熟悉 Redis 缓存"))
                .containsExactly(fact);
        assertThat(store.findRelevant("bob", "熟悉 Redis 缓存")).isEmpty();
        assertThat(store.findRelevant("alice", "掌握 Kubernetes 容器编排")).isEmpty();
        var edited = store.revise("alice", fact.id(), fact.version(), "参与 Redis 缓存维护");
        assertThat(edited.source()).isEqualTo(origin);
        assertThat(edited.version()).isEqualTo(2);
        assertThat(store.findRelevant("alice", "熟悉 Redis 缓存")).containsExactly(edited);
        assertThat(store.activeByEvidenceIds("alice", java.util.List.of(fact.evidenceId())))
                .isEmpty();
        assertThatThrownBy(() -> store.revoke("alice", fact.id(), fact.version()))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode().value()).isEqualTo(409));
        store.revoke("alice", edited.id(), edited.version());
        assertThat(store.findRelevant("alice", "熟悉 Redis 缓存")).isEmpty();
        assertThat(store.save("alice", origin, "负责 Redis 缓存", "需要缓存开发经验").revoked()).isTrue();
    }
}
