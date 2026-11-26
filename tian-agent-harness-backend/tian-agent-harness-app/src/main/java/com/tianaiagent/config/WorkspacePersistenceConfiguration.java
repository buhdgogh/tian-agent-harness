package com.tianaiagent.config;

import com.tianaiagent.domain.agent.adapter.repository.HarnessRevisionRepository;
import com.tianaiagent.infrastructure.adapter.repository.agent.FileHarnessRevisionRepository;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianaiagent.domain.agent.adapter.repository.AgentPresetStore;
import com.tianaiagent.domain.agent.adapter.repository.AgentRunRepository;
import com.tianaiagent.domain.agent.adapter.repository.ModelProviderStore;
import com.tianaiagent.domain.agent.adapter.repository.ToolCredentialStore;
import com.tianaiagent.infrastructure.adapter.repository.MysqlWorkspaceDatabase;
import com.tianaiagent.infrastructure.adapter.repository.agent.FileAgentPresetStore;
import com.tianaiagent.infrastructure.adapter.repository.agent.DirectoryAgentPresetStore;
import com.tianaiagent.types.storage.FileConstant;
import com.tianaiagent.infrastructure.adapter.repository.agent.FileAgentRunRepository;
import com.tianaiagent.infrastructure.adapter.repository.agent.ClickHouseAgentRunRepository;
import com.tianaiagent.infrastructure.adapter.repository.agent.FileModelProviderStore;
import com.tianaiagent.infrastructure.adapter.repository.agent.EncryptedToolCredentialStore;
import com.tianaiagent.infrastructure.adapter.repository.agent.MysqlAgentPresetStore;
import com.tianaiagent.infrastructure.adapter.repository.agent.MysqlAgentRunRepository;
import com.tianaiagent.infrastructure.adapter.repository.agent.MysqlModelProviderStore;
import com.tianaiagent.infrastructure.dao.mysql.AgentRunMapper;
import com.tianaiagent.infrastructure.dao.mysql.ModelProviderMapper;
import com.tianaiagent.infrastructure.dao.mysql.ToolCredentialMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.net.URI;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
class WorkspacePersistenceConfiguration {
    @Bean
    HarnessRevisionRepository harnessRevisionRepository(ObjectMapper mapper) {
        return new FileHarnessRevisionRepository(
                java.nio.file.Path.of(FileConstant.FILE_SAVE_DIR, "harness-revisions"), mapper);
    }

    @Bean
    ToolCredentialStore toolCredentialStore(ObjectProvider<MysqlWorkspaceDatabase> mysql) {
        var database = mysql.getIfAvailable();
        return new EncryptedToolCredentialStore(database == null ? null : database.mapper(ToolCredentialMapper.class));
    }

    @Bean
    AgentPresetStore agentPresetStore(ObjectMapper mapper, ObjectProvider<MysqlWorkspaceDatabase> mysql,
                                     @Value("${agent.skills.directory:}") String skillDirectory) {
        var database = mysql.getIfAvailable();
        var legacy = database == null ? new FileAgentPresetStore(mapper) : new MysqlAgentPresetStore(database.dataSource());
        var root = skillDirectory.isBlank() ? java.nio.file.Path.of(FileConstant.FILE_SAVE_DIR, "skills") : java.nio.file.Path.of(skillDirectory);
        var store = new DirectoryAgentPresetStore(legacy, database == null ? null : database.dataSource(), mapper,
                root, java.nio.file.Path.of(FileConstant.FILE_SAVE_DIR, "agent-presets"));
        store.migrateLegacy();
        return store;
    }

    @Bean
    @ConditionalOnProperty(name = "agent.persistence.mysql.enabled", havingValue = "true")
    MysqlWorkspaceDatabase mysqlWorkspaceDatabase(
            @Value("${agent.persistence.mysql.jdbc-url:}") String url,
            @Value("${agent.persistence.mysql.username:}") String username,
            @Value("${agent.persistence.mysql.password:${MYSQL_PASSWORD:}}") String password) {
        return new MysqlWorkspaceDatabase(url, username, password,
                schema("tian_ai_agent.sql"));
    }

    private static Resource schema(String filename) {
        Resource packaged = new ClassPathResource("db/mysql/" + filename);
        if (packaged.exists()) return packaged;

        // IDEA 直接运行时可从项目根目录或 app 模块的工作目录读取建表脚本。
        Resource local = new FileSystemResource("docs/mysql/" + filename);
        if (local.exists()) return local;
        Resource fromApp = new FileSystemResource("../docs/mysql/" + filename);
        if (fromApp.exists()) return fromApp;
        throw new IllegalStateException("找不到 MySQL 建表脚本: " + filename);
    }

    @Bean
    AgentRunRepository agentRunRepository(ObjectMapper mapper, ObjectProvider<MysqlWorkspaceDatabase> mysql,
            @Value("${agent.persistence.clickhouse.enabled:true}") boolean clickHouse,
            @Value("${agent.persistence.clickhouse.url:http://127.0.0.1:18123/}") URI endpoint,
            @Value("${agent.persistence.clickhouse.database:tian_traces}") String traceDatabase,
            @Value("${agent.persistence.clickhouse.username:default}") String traceUser,
            @Value("${agent.persistence.clickhouse.password:}") String tracePassword) {
        var previous = new FileAgentRunRepository(mapper);
        var database = mysql.getIfAvailable();
        AgentRunRepository legacy = previous;
        if (database != null) {
            var repository = new MysqlAgentRunRepository(database.mapper(AgentRunMapper.class), database.transactions());
            repository.importLegacy(previous);
            legacy = repository;
        }
        return clickHouse
                ? new ClickHouseAgentRunRepository(endpoint, traceDatabase, traceUser, tracePassword, mapper, legacy)
                : legacy;
    }

    @Bean
    ModelProviderStore modelProviderStore(ObjectMapper mapper, ObjectProvider<MysqlWorkspaceDatabase> mysql) {
        var previous = new FileModelProviderStore(mapper);
        var database = mysql.getIfAvailable();
        if (database == null) return previous;
        var store = new MysqlModelProviderStore(database.mapper(ModelProviderMapper.class), database.transactions());
        store.importLegacy(previous);
        return store;
    }
}
