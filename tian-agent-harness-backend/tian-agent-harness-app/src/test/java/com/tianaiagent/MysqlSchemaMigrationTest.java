package com.tianaiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianaiagent.domain.conversation.adapter.repository.ConversationSummaryStore.Summary;
import com.tianaiagent.infrastructure.adapter.repository.MysqlWorkspaceDatabase;
import com.tianaiagent.infrastructure.adapter.repository.conversation.MysqlConversationSummaryStore;
import com.tianaiagent.infrastructure.adapter.repository.agent.MysqlAgentRunRepository;
import com.tianaiagent.infrastructure.dao.mysql.AgentRunMapper;
import com.tianaiagent.domain.agent.model.entity.AgentRun;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;

import static org.assertj.core.api.Assertions.*;

/** Requires an empty, disposable database named tian_schema_test_*. */
@EnabledIfEnvironmentVariable(named = "MYSQL_MIGRATION_TEST_URL", matches = "jdbc:mysql:.*")
class MysqlSchemaMigrationTest {
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path skillDirectory;
    @Test
    void preservesLegacyRowsProjectsProfilesAndCanBeRepeated() {
        String url = System.getenv("MYSQL_MIGRATION_TEST_URL");
        String user = System.getenv("MYSQL_MIGRATION_TEST_USER");
        String password = System.getenv("MYSQL_MIGRATION_TEST_PASSWORD");
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).startsWith("tian_schema_test_");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()", Integer.class)).isZero();
        jdbc.execute("CREATE TABLE agent_long_term_memory (owner_id VARCHAR(300) PRIMARY KEY, summary_text LONGTEXT NOT NULL, facts_json LONGTEXT NOT NULL, source_message_count INT NOT NULL, updated_at VARCHAR(40) NOT NULL)");
        jdbc.update("INSERT INTO agent_long_term_memory VALUES (?,?,?,?,?)", "medical-agent:chat1", "旧摘要", "[\"已创建工程\"]", 6, "2026-01-02T03:04:05Z");
        jdbc.execute("CREATE TABLE agent_account_profile (owner_id VARCHAR(32) PRIMARY KEY, facts_json JSON NOT NULL, preferences_json JSON NOT NULL, updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6))");
        jdbc.update("INSERT INTO agent_account_profile(owner_id,facts_json,preferences_json) VALUES (?,?,?)", "alice", "{\"occupation\":\"Java 开发\",\"historic_key\":\"保留\"}", "{\"output_format\":\"Markdown\"}");
        for (int repeat = 0; repeat < 2; repeat++) {
            try (var database = new MysqlWorkspaceDatabase(url, user, password, new ClassPathResource("db/mysql/tian_ai_agent.sql"))) {
                var summaries = new MysqlConversationSummaryStore(database, new ObjectMapper());
                assertThat(summaries.find("medical-agent:chat1")).contains(new Summary("medical-agent:chat1", "旧摘要", List.of("已创建工程"), 6, "2026-01-02T03:04:05Z"));
                assertThat(jdbc.queryForObject("SELECT occupation FROM agent_account_profile WHERE owner_id='alice'", String.class)).isEqualTo("Java 开发");
                assertThat(jdbc.queryForObject("SELECT output_format FROM agent_account_profile WHERE owner_id='alice'", String.class)).isEqualTo("Markdown");
                assertThat(jdbc.queryForObject("SELECT JSON_UNQUOTE(JSON_EXTRACT(facts_json,'$.historic_key')) FROM agent_account_profile WHERE owner_id='alice'", String.class)).isEqualTo("保留");
                var updated = new Summary("other", "新摘要", List.of("新事实"), 10, "2026-01-03T00:00:00Z");
                summaries.save(updated);
                summaries.save(updated);
                assertThat(summaries.find("other")).contains(updated);
                var runs = new MysqlAgentRunRepository(database.mapper(AgentRunMapper.class), database.transactions());
                var time = java.time.Instant.parse("2026-01-02T03:04:05Z");
                var summary = new AgentRun.Summary("a".repeat(32), "alice", "CHAT", null, null, "COMPLETED", time,
                        1500, 1, 100L, 20L, 120L, null, 80L, 100L, 1000L);
                runs.save(new AgentRun(summary, List.of(new AgentRun.Event("MODEL", "chat", "provider", "model", "SUCCESS",
                        time, 1000, 100, 20, 120, null, null, null, 80))));
                var restored = runs.find(summary.id()).orElseThrow();
                assertThat(restored.summary().cacheHitRate()).isEqualTo(0.8);
                assertThat(restored.summary().outputTokensPerSecond()).isEqualTo(20.0);
                assertThat(restored.events().getFirst().cachedInputTokens()).isEqualTo(80);
            }
        }
        try (var database = new MysqlWorkspaceDatabase(url, user, password, new ClassPathResource("db/mysql/tian_ai_agent.sql"))) {
            var legacy = new com.tianaiagent.infrastructure.adapter.repository.agent.MysqlAgentPresetStore(database.dataSource());
            var old = new com.tianaiagent.domain.agent.model.valobj.AgentPreset("b".repeat(32), "迁移 Skill", "目录简介", "# 原始正文\n保留\n", true);
            legacy.insert("alice", com.tianaiagent.domain.agent.model.valobj.AgentPreset.Kind.SKILL, old);
            legacy.insert("alice", com.tianaiagent.domain.agent.model.valobj.AgentPreset.Kind.PROMPT_TEMPLATE, old);
            var skills = new com.tianaiagent.infrastructure.adapter.repository.agent.DirectoryAgentPresetStore(legacy,
                    database.dataSource(), new ObjectMapper(), skillDirectory.resolve("skills"), skillDirectory.resolve("legacy"));
            skills.migrateLegacy();
            skills.migrateLegacy();
            assertThat(skills.enabledSkill("alice", old.id())).contains(old);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_preset WHERE preset_kind='SKILL'", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_preset WHERE preset_kind='PROMPT_TEMPLATE'", Integer.class)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT directory_path FROM agent_skill WHERE owner_id='alice'", String.class)).isEqualTo("alice/" + old.id());
            assertThat(jdbc.queryForObject("SELECT content_sha256 FROM agent_skill WHERE owner_id='alice'", String.class)).hasSize(64);
            assertThat(skillDirectory.resolve("skills/.migration-backup/alice/" + old.id() + ".json")).exists();
            // An index failure must roll the Markdown back instead of leaving the UI's failed edit in effect.
            jdbc.execute("RENAME TABLE agent_skill TO agent_skill_test_unavailable");
            var edited = new com.tianaiagent.domain.agent.model.valobj.AgentPreset(old.id(), old.name(), old.description(), "不应生效", true);
            assertThatThrownBy(() -> skills.update("alice", com.tianaiagent.domain.agent.model.valobj.AgentPreset.Kind.SKILL, edited)).isInstanceOf(RuntimeException.class);
            jdbc.execute("RENAME TABLE agent_skill_test_unavailable TO agent_skill");
            assertThat(skills.enabledSkill("alice", old.id())).contains(old);
            assertThat(skills.delete("alice", com.tianaiagent.domain.agent.model.valobj.AgentPreset.Kind.SKILL, old.id())).isTrue();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_skill", Integer.class)).isZero();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='agent_long_term_memory'", Integer.class)).isZero();
        jdbc.execute("CREATE TABLE agent_long_term_memory LIKE agent_memory_summary");
        assertThatThrownBy(() -> new MysqlWorkspaceDatabase(url, user, password, new ClassPathResource("db/mysql/tian_ai_agent.sql")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("新旧摘要表并存");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_memory_summary", Integer.class)).isEqualTo(2);
    }
}
