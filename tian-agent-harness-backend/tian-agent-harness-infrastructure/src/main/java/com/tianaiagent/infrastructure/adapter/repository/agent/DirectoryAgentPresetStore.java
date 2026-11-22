package com.tianaiagent.infrastructure.adapter.repository.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianaiagent.domain.agent.adapter.repository.AgentPresetStore;
import com.tianaiagent.domain.agent.model.valobj.AgentPreset;
import com.tianaiagent.domain.agent.model.valobj.AgentPreset.Kind;
import org.springframework.jdbc.core.JdbcTemplate;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/** SKILL.md is authoritative; SQL contains only a rebuildable catalog. Prompts retain their existing store. */
public final class DirectoryAgentPresetStore implements AgentPresetStore {
    private static final int MAX_FILE_BYTES = 128 * 1024;
    private final AgentPresetStore prompts;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Path root;
    private final Path legacyRoot;

    public DirectoryAgentPresetStore(AgentPresetStore prompts, DataSource database, ObjectMapper json,
                                     Path root, Path legacyRoot) {
        this.prompts = prompts;
        this.jdbc = database == null ? null : new JdbcTemplate(database);
        this.json = json;
        try {
            Files.createDirectories(root.toAbsolutePath().normalize());
            this.root = root.toRealPath();
            this.legacyRoot = legacyRoot.toAbsolutePath().normalize();
        } catch (IOException error) { throw failure(error); }
    }

    @Override public synchronized List<AgentPreset> list(String owner, Kind kind) {
        return kind == Kind.SKILL ? catalog(owner) : prompts.list(owner, kind);
    }

    @Override public synchronized List<SkillSummary> enabledSkillSummaries(String owner) {
        // Refresh derived metadata so manual SKILL.md edits and newly installed folders become visible.
        var refreshed = catalog(owner);
        if (jdbc != null) return jdbc.query("SELECT skill_id,name,description FROM agent_skill WHERE owner_id=? AND enabled=TRUE ORDER BY name,skill_id",
                (row, n) -> new SkillSummary(row.getString(1), row.getString(2), row.getString(3)), owner);
        return refreshed.stream().filter(AgentPreset::enabled)
                .map(skill -> new SkillSummary(skill.id(), skill.name(), skill.description())).toList();
    }

    @Override public synchronized Optional<AgentPreset> enabledSkill(String owner, String id) {
        Path file = skillFile(owner, id);
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
        var skill = read(file, id);
        index(owner, skill, file);
        return skill.enabled() ? Optional.of(skill) : Optional.empty();
    }

    @Override public synchronized void insert(String owner, Kind kind, AgentPreset preset) {
        if (kind != Kind.SKILL) { prompts.insert(owner, kind, preset); return; }
        Path file = skillFile(owner, preset.id());
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) throw new IllegalStateException("Skill ID 已存在");
        write(owner, file, preset);
    }

    @Override public synchronized boolean update(String owner, Kind kind, AgentPreset preset) {
        if (kind != Kind.SKILL) return prompts.update(owner, kind, preset);
        Path file = skillFile(owner, preset.id());
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return false;
        write(owner, file, preset);
        return true;
    }

    @Override public synchronized boolean delete(String owner, Kind kind, String id) {
        if (kind != Kind.SKILL) return prompts.delete(owner, kind, id);
        Path file = skillFile(owner, id);
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return false;
        Path directory = file.getParent();
        Path archived = checked(root.resolve(".trash").resolve(owner).resolve(id + "-" + UUID.randomUUID()));
        try {
            Files.createDirectories(archived.getParent());
            checked(archived);
            Files.move(directory, archived, StandardCopyOption.ATOMIC_MOVE);
            try {
                if (jdbc != null) jdbc.update("DELETE FROM agent_skill WHERE owner_id=? AND skill_id=?", owner, id);
            } catch (RuntimeException error) {
                Files.move(archived, directory, StandardCopyOption.ATOMIC_MOVE);
                throw error;
            }
            return true;
        } catch (IOException error) { throw failure(error); }
    }

    @Override public synchronized String readSkillResource(String owner, String id, String relativePath) {
        if (enabledSkill(owner, id).isEmpty()) throw new IllegalArgumentException("Skill 不可用");
        if (relativePath == null || relativePath.contains("\\") || relativePath.contains(":")
                || relativePath.startsWith("/") || relativePath.split("/").length < 2
                || Arrays.asList(relativePath.split("/", -1)).stream().anyMatch(part -> part.isBlank() || part.equals(".") || part.equals(".."))
                || !Set.of("references", "assets", "scripts").contains(relativePath.split("/")[0])) {
            throw new IllegalArgumentException("资源路径必须位于 references、assets 或 scripts 内");
        }
        Path directory = skillFile(owner, id).getParent();
        Path resource = checked(directory.resolve(relativePath));
        if (!resource.startsWith(directory)) throw new IllegalArgumentException("资源路径越界");
        try {
            if (!Files.isRegularFile(resource, LinkOption.NOFOLLOW_LINKS) || Files.size(resource) > MAX_FILE_BYTES)
                throw new IllegalArgumentException("资源不存在或超过 128 KiB");
            return Files.readString(resource, StandardCharsets.UTF_8);
        } catch (IOException error) { throw failure(error); }
    }

    @Override public synchronized List<String> listSkillResources(String owner, String id) {
        if (enabledSkill(owner, id).isEmpty()) throw new IllegalArgumentException("Skill 不可用");
        Path directory = skillFile(owner, id).getParent();
        List<String> result = new ArrayList<>();
        for (String folder : List.of("references", "assets", "scripts")) {
            Path start = checked(directory.resolve(folder));
            if (!Files.isDirectory(start, LinkOption.NOFOLLOW_LINKS)) continue;
            try (var paths = Files.walk(start, 8)) {
                for (Path path : paths.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).limit(200 - result.size()).toList()) {
                    checked(path);
                    result.add(directory.relativize(path).toString().replace('\\', '/'));
                    if (result.size() >= 200) return result.stream().sorted().toList();
                }
            } catch (IOException error) { throw failure(error); }
        }
        return result.stream().sorted().toList();
    }

    public synchronized void migrateLegacy() {
        if (jdbc != null) {
            var owners = jdbc.queryForList("SELECT DISTINCT owner_id FROM agent_preset WHERE preset_kind='SKILL'", String.class);
            for (String owner : owners) for (var old : prompts.list(owner, Kind.SKILL)) {
                migrateOne(owner, old);
                // Keep a recoverable source copy before removing the legacy body from SQL.
                backup(owner, old);
                int deleted = jdbc.update("DELETE FROM agent_preset WHERE owner_id=? AND preset_kind='SKILL' AND preset_id=? "
                                + "AND BINARY content=BINARY ? AND BINARY name=BINARY ? AND BINARY description=BINARY ? AND enabled=?",
                        owner, old.id(), old.content(), old.name(), old.description(), old.enabled());
                if (deleted != 1) throw new IllegalStateException("旧 Skill 在迁移期间发生变化，已保留副本，请停止旧后端并重试");
            }
        }
        // File-mode installations used account/SKILL/id.json; keep those originals as migrated backups.
        if (!Files.isDirectory(legacyRoot)) return;
        try (var owners = Files.newDirectoryStream(legacyRoot)) {
            for (Path ownerDirectory : owners) {
                String owner = ownerDirectory.getFileName().toString();
                if (!validOwner(owner)) continue;
                Path legacy = ownerDirectory.resolve("SKILL");
                if (!Files.isDirectory(legacy, LinkOption.NOFOLLOW_LINKS)) continue;
                if (!legacy.toRealPath().startsWith(legacyRoot.toRealPath())) throw new IllegalArgumentException("旧 Skill 目录存在越界链接");
                try (var files = Files.newDirectoryStream(legacy, "*.json")) {
                    for (Path file : files) {
                        if (Files.isSymbolicLink(file) || !file.toRealPath().startsWith(legacyRoot.toRealPath()))
                            throw new IllegalArgumentException("旧 Skill 文件存在越界链接");
                        if (Files.size(file) > MAX_FILE_BYTES) throw new IllegalArgumentException("旧 Skill 文件过大");
                        var old = json.readValue(file.toFile(), AgentPreset.class);
                        migrateOne(owner, old);
                        Files.move(file, file.resolveSibling(file.getFileName() + ".migrated"));
                    }
                }
            }
        } catch (IOException error) { throw failure(error); }
    }

    private void migrateOne(String owner, AgentPreset old) {
        Path file = skillFile(owner, old.id());
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            if (!read(file, old.id()).equals(old)) throw new IllegalStateException("Skill 迁移冲突：目录与旧记录不同，两份内容均已保留");
            index(owner, old, file);
        } else write(owner, file, old);
    }

    private void backup(String owner, AgentPreset old) {
        Path file = checked(root.resolve(".migration-backup").resolve(owner).resolve(old.id() + ".json"));
        try {
            byte[] data = json.writeValueAsBytes(old);
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) atomicWrite(file, data);
            else if (!json.readValue(file.toFile(), AgentPreset.class).equals(old))
                throw new IllegalStateException("Skill 迁移备份冲突，未删除旧记录");
        } catch (IOException error) { throw failure(error); }
    }

    private List<AgentPreset> catalog(String owner) {
        owner(owner);
        Path directory = checked(root.resolve(owner));
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            if (jdbc != null) jdbc.update("DELETE FROM agent_skill WHERE owner_id=?", owner);
            return List.of();
        }
        List<AgentPreset> skills = new ArrayList<>();
        try (var directories = Files.newDirectoryStream(directory)) {
            for (Path entry : directories) {
                String id = entry.getFileName().toString();
                if (!id.matches("[a-f0-9]{32}")) continue;
                Path file = skillFile(owner, id);
                if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) continue;
                var skill = read(file, id);
                index(owner, skill, file);
                skills.add(skill);
            }
        } catch (IOException error) { throw failure(error); }
        if (jdbc != null) {
            // Remove stale catalog rows only; never remove an unrecognized directory or resource.
            var ids = skills.stream().map(AgentPreset::id).collect(java.util.stream.Collectors.toSet());
            for (String id : jdbc.queryForList("SELECT skill_id FROM agent_skill WHERE owner_id=?", String.class, owner))
                if (!ids.contains(id)) jdbc.update("DELETE FROM agent_skill WHERE owner_id=? AND skill_id=?", owner, id);
        }
        return skills.stream().sorted(Comparator.comparing(AgentPreset::name).thenComparing(AgentPreset::id)).toList();
    }

    private void write(String owner, Path file, AgentPreset preset) {
        try {
            byte[] previous = Files.exists(file, LinkOption.NOFOLLOW_LINKS) ? Files.readAllBytes(checked(file)) : null;
            String document = "---\nname: " + json.writeValueAsString(preset.name())
                    + "\ndescription: " + json.writeValueAsString(preset.description())
                    + "\nenabled: " + preset.enabled() + "\n---\n" + preset.content();
            byte[] bytes = document.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_FILE_BYTES) throw new IllegalArgumentException("Skill 文件超过 128 KiB");
            for (String folder : List.of("references", "assets", "scripts")) {
                Path resourceDirectory = checked(file.getParent().resolve(folder));
                Files.createDirectories(resourceDirectory);
                checked(resourceDirectory);
            }
            atomicWrite(file, bytes);
            try {
                if (!read(file, preset.id()).equals(preset)) throw new IllegalStateException("Skill 落盘校验失败");
                index(owner, preset, file);
            } catch (RuntimeException error) {
                if (previous == null) Files.delete(file); else atomicWrite(file, previous);
                throw error;
            }
        } catch (IOException error) { throw failure(error); }
    }

    private AgentPreset read(Path file, String id) {
        try {
            checked(file);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_FILE_BYTES)
                throw new IllegalArgumentException("Skill 文件不存在或超过 128 KiB");
            String document = Files.readString(file, StandardCharsets.UTF_8);
            // Normalize only the header; preserve the Markdown body exactly for migration and editing.
            int opening = document.startsWith("---\r\n") ? 5 : document.startsWith("---\n") ? 4 : -1;
            if (opening < 0) throw new IllegalArgumentException("SKILL.md 缺少 YAML 元数据");
            int end = document.indexOf("\n---", opening);
            if (end < 0 || end > 8192) throw new IllegalArgumentException("Skill 元数据格式无效或过长");
            int body = end + 4;
            if (document.startsWith("\r\n", body)) body += 2;
            else if (document.startsWith("\n", body)) body++;
            else if (body != document.length()) throw new IllegalArgumentException("Skill 元数据结束符无效");
            var options = new LoaderOptions();
            options.setAllowDuplicateKeys(false);
            options.setMaxAliasesForCollections(0);
            options.setCodePointLimit(8192);
            Object loaded = new Yaml(new SafeConstructor(options)).load(document.substring(opening, end));
            if (!(loaded instanceof Map<?, ?> header) || !(header.get("name") instanceof String name)
                    || !(header.get("description") instanceof String description) || name.isBlank()
                    || name.length() > 100 || description.length() > 500
                    || (header.containsKey("enabled") && !(header.get("enabled") instanceof Boolean)))
                throw new IllegalArgumentException("Skill 名称、简介或启用状态无效");
            return new AgentPreset(id, name, description, document.substring(body), !Boolean.FALSE.equals(header.get("enabled")));
        } catch (IOException error) { throw failure(error); }
    }

    private void index(String owner, AgentPreset skill, Path file) {
        if (jdbc == null) return;
        try {
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(checked(file))));
            jdbc.update("""
                    INSERT INTO agent_skill(owner_id,skill_id,name,description,directory_path,enabled,content_sha256)
                    VALUES (?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE name=VALUES(name),description=VALUES(description),
                    directory_path=VALUES(directory_path),enabled=VALUES(enabled),content_sha256=VALUES(content_sha256)
                    """, owner, skill.id(), skill.name(), skill.description(), owner + "/" + skill.id(), skill.enabled(), digest);
        } catch (IOException | java.security.NoSuchAlgorithmException error) { throw failure(error); }
    }

    private Path skillFile(String owner, String id) {
        owner(owner);
        if (id == null || !id.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("Skill ID 无效");
        return checked(root.resolve(owner).resolve(id).resolve("SKILL.md"));
    }

    private void owner(String owner) { if (!validOwner(owner)) throw new IllegalArgumentException("Skill 账号无效"); }
    private boolean validOwner(String owner) { return owner != null && owner.matches("[a-zA-Z0-9_-]{1,64}"); }

    private Path checked(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        if (!normalized.startsWith(root)) throw new IllegalArgumentException("Skill 路径越界");
        try {
            Path current = root;
            for (Path segment : root.relativize(normalized)) {
                current = current.resolve(segment);
                if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)
                        && (Files.isSymbolicLink(current) || !current.toRealPath().equals(current)))
                    throw new IllegalArgumentException("Skill 路径不允许符号链接或目录联接");
            }
            return normalized;
        } catch (IOException error) { throw failure(error); }
    }

    private void atomicWrite(Path file, byte[] bytes) throws IOException {
        checked(file);
        Files.createDirectories(file.getParent());
        checked(file);
        Path temporary = Files.createTempFile(file.getParent(), ".skill-", ".tmp");
        try {
            Files.write(temporary, bytes);
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
    }

    private static IllegalStateException failure(Exception error) { return new IllegalStateException("Skill 目录读写失败", error); }
}
