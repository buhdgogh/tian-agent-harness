package com.tianaiagent.infrastructure.adapter.repository.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianaiagent.domain.agent.adapter.repository.AgentPresetStore;
import com.tianaiagent.domain.agent.model.valobj.AgentPreset;
import com.tianaiagent.domain.agent.model.valobj.AgentPreset.Kind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DirectoryAgentPresetStoreTest {
    @TempDir Path temp;
    private final ObjectMapper json = new ObjectMapper();
    private final String id = "a".repeat(32);
    private final AgentPresetStore prompts = mock(AgentPresetStore.class);

    private DirectoryAgentPresetStore store() {
        return new DirectoryAgentPresetStore(prompts, null, json, temp.resolve("skills"), temp.resolve("legacy"));
    }

    @Test
    void roundTripsMarkdownAndPreservesResourcesAcrossUpdatesAndRestart() throws Exception {
        var store = store();
        var original = new AgentPreset(id, "中文：\"Skill\"", "多行\n简介", "# 指导\r\n\n保留末尾换行\n", true);
        store.insert("alice", Kind.SKILL, original);
        Path folder = temp.resolve("skills/alice/" + id);
        assertThat(Files.readString(folder.resolve("SKILL.md"))).startsWith("---\nname:").contains(original.content());
        Files.createDirectories(folder.resolve("references"));
        Files.writeString(folder.resolve("references/guide.md"), "参考资料");
        assertThat(store().enabledSkill("alice", id)).contains(original);
        assertThat(store.enabledSkill("bob", id)).isEmpty();
        assertThat(store.listSkillResources("alice", id)).containsExactly("references/guide.md");
        assertThat(store.readSkillResource("alice", id, "references/guide.md")).isEqualTo("参考资料");
        var disabled = new AgentPreset(id, original.name(), original.description(), "更新正文", false);
        assertThat(store.update("alice", Kind.SKILL, disabled)).isTrue();
        assertThat(store.enabledSkillSummaries("alice")).isEmpty();
        assertThat(store.list("alice", Kind.SKILL)).containsExactly(disabled);
        assertThat(Files.readString(folder.resolve("references/guide.md"))).isEqualTo("参考资料");
        assertThatThrownBy(() -> store.readSkillResource("alice", id, "references/guide.md")).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(prompts);
    }

    @Test
    void rejectsTraversalAndUnsafeYamlAndArchivesTheWholeSkill() throws Exception {
        var store = store();
        store.insert("alice", Kind.SKILL, new AgentPreset(id, "Skill", "简介", "内容", true));
        for (String path : List.of("../SKILL.md", "references/../../secret", "C:/secret", "references\\secret", "/secret", "references//secret"))
            assertThatThrownBy(() -> store.readSkillResource("alice", id, path)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.list("../outside", Kind.SKILL)).isInstanceOf(IllegalArgumentException.class);
        assertThat(store.delete("alice", Kind.SKILL, id)).isTrue();
        assertThat(store.list("alice", Kind.SKILL)).isEmpty();
        try (var files = Files.walk(temp.resolve("skills/.trash"))) {
            assertThat(files.filter(path -> path.getFileName().toString().equals("SKILL.md")).count()).isEqualTo(1);
        }
        Path bad = temp.resolve("skills/alice/" + id + "/SKILL.md");
        Files.createDirectories(bad.getParent());
        Files.writeString(bad, "---\nname: !!java.lang.String [unsafe]\ndescription: text\n---\nbody");
        assertThatThrownBy(() -> store.enabledSkill("alice", id)).isInstanceOf(RuntimeException.class);
    }

    @Test
    void migratesFileModeIdempotentlyAndLeavesPromptsInTheirExistingStore() throws Exception {
        Path old = temp.resolve("legacy/alice/SKILL/" + id + ".json");
        Files.createDirectories(old.getParent());
        var preset = new AgentPreset(id, "旧 Skill", "简介", "旧正文", true);
        json.writeValue(old.toFile(), preset);
        var store = store();
        store.migrateLegacy();
        store.migrateLegacy();
        assertThat(store.enabledSkill("alice", id)).contains(preset);
        assertThat(old.resolveSibling(old.getFileName() + ".migrated")).exists();
        when(prompts.list("alice", Kind.PROMPT_TEMPLATE)).thenReturn(List.of(preset));
        assertThat(store.list("alice", Kind.PROMPT_TEMPLATE)).containsExactly(preset);
    }

    @Test
    void preservesBothCopiesOnMigrationConflictAndReflectsManualEdits() throws Exception {
        var store = store();
        var current = new AgentPreset(id, "现有 Skill", "简介", "当前内容", true);
        store.insert("alice", Kind.SKILL, current);
        Path old = temp.resolve("legacy/alice/SKILL/" + id + ".json");
        Files.createDirectories(old.getParent());
        json.writeValue(old.toFile(), new AgentPreset(id, "旧 Skill", "简介", "不同内容", true));
        assertThatThrownBy(store::migrateLegacy).hasMessageContaining("迁移冲突");
        assertThat(old).exists();
        assertThat(store.enabledSkill("alice", id)).contains(current);
        Path file = temp.resolve("skills/alice/" + id + "/SKILL.md");
        Files.writeString(file, Files.readString(file).replace("现有 Skill", "手工更新"));
        assertThat(store.enabledSkillSummaries("alice")).containsExactly(new AgentPresetStore.SkillSummary(id, "手工更新", "简介"));
    }
}
