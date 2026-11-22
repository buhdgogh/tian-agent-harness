package com.tianaiagent.infrastructure.adapter.repository;

import com.tianaiagent.domain.conversation.service.UserProfileFields;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.HashSet;

/** Idempotent additive changes after the schema script's atomic legacy table rename. */
public final class MysqlSchemaMigration {
    private final JdbcTemplate jdbc;

    public MysqlSchemaMigration(DataSource dataSource) { jdbc = new JdbcTemplate(dataSource); }

    public void migrate() {
        Integer legacy = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name='agent_long_term_memory' AND table_type='BASE TABLE'
                """, Integer.class);
        if (legacy != null && legacy > 0) {
            throw new IllegalStateException("新旧摘要表并存：请先核对 agent_long_term_memory 与 agent_memory_summary，迁移不会覆盖或删除任何一套数据");
        }
        String summaryJsonType = jdbc.queryForObject("""
                SELECT data_type FROM information_schema.columns WHERE table_schema=DATABASE()
                AND table_name='agent_memory_summary' AND column_name='facts_json'
                """, String.class);
        if (!"json".equalsIgnoreCase(summaryJsonType)) {
            Integer invalid = jdbc.queryForObject("SELECT COUNT(*) FROM agent_memory_summary WHERE NOT JSON_VALID(facts_json)", Integer.class);
            if (invalid != null && invalid > 0) throw new IllegalStateException("会话摘要存在无效 JSON，原始数据已保留，请修复后重试迁移");
            jdbc.execute("ALTER TABLE agent_memory_summary MODIFY COLUMN facts_json JSON NOT NULL");
        }
        var columns = new HashSet<>(jdbc.queryForList("""
                SELECT column_name FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name='agent_account_profile'
                """, String.class));
        var additions = new ArrayList<String>();
        UserProfileFields.FACTS.keySet().stream().sorted().filter(key -> !columns.contains(key))
                .forEach(key -> additions.add(projection(key, "facts_json")));
        UserProfileFields.PREFERENCES.keySet().stream().sorted().filter(key -> !columns.contains(key))
                .forEach(key -> additions.add(projection(key, "preferences_json")));
        if (!additions.isEmpty()) jdbc.execute("ALTER TABLE agent_account_profile " + String.join(", ", additions));
        addAuditColumns("agent_run", java.util.Map.of("cached_input_tokens", "BIGINT NULL",
                "cache_eligible_input_tokens", "BIGINT NULL", "model_elapsed_ms", "BIGINT NULL"));
        addAuditColumns("agent_request_log", java.util.Map.of("cached_input_tokens", "INT NULL"));
    }

    private void addAuditColumns(String table, java.util.Map<String, String> additions) {
        var existing = new HashSet<>(jdbc.queryForList("SELECT column_name FROM information_schema.columns "
                + "WHERE table_schema=DATABASE() AND table_name=?", String.class, table));
        var missing = additions.entrySet().stream().filter(field -> !existing.contains(field.getKey()))
                .map(field -> "ADD COLUMN " + field.getKey() + " " + field.getValue()).toList();
        if (!missing.isEmpty()) jdbc.execute("ALTER TABLE " + table + " " + String.join(", ", missing));
    }

    private static String projection(String key, String source) {
        // Names come only from the application allowlist, never from an HTTP request.
        if (!key.matches("[a-z_]+")) throw new IllegalArgumentException("非法画像字段");
        return "ADD COLUMN `" + key + "` VARCHAR(160) GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT("
                + source + ", '$." + key + "'))) VIRTUAL";
    }
}
