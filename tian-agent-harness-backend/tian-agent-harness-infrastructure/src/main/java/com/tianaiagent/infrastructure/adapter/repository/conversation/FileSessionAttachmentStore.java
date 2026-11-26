package com.tianaiagent.infrastructure.adapter.repository.conversation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianaiagent.domain.conversation.adapter.repository.SessionAttachmentStore;
import com.tianaiagent.domain.conversation.model.valobj.SessionAttachment;
import com.tianaiagent.domain.conversation.service.ConversationScope;
import com.tianaiagent.domain.conversation.service.SessionAttachmentService.AttachmentNotFoundException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/** Independent from knowledge-base files, SQLite, parse caches and vector indexes. Single-server file storage. */
public final class FileSessionAttachmentStore implements SessionAttachmentStore {
    private final Path root;
    private final ObjectMapper mapper;
    private final Object[] locks = new Object[64];

    public FileSessionAttachmentStore(Path root, ObjectMapper mapper) {
        this.root = root.toAbsolutePath().normalize();
        this.mapper = mapper;
        java.util.Arrays.setAll(locks, index -> new Object());
    }

    @Override public SessionAttachment create(String conversationId, String fileName, byte[] bytes, int maximumFiles) {
        synchronized (lock(conversationId)) {
            if (list(conversationId).size() >= maximumFiles) throw new IllegalArgumentException("当前会话附件数量已达上限");
            var attachment = new SessionAttachment(UUID.randomUUID().toString().replace("-", ""), fileName,
                    bytes.length, "PARSING", 0, null, Instant.now().toString());
            Path directory = item(conversationId, attachment.id());
            try {
                Files.createDirectories(directory);
                // Keep this marker even after the last file is removed: previous answers remain session-private.
                Files.writeString(session(conversationId).resolve(".private"), "session-only");
                Files.write(directory.resolve("original.bin"), bytes);
                writeMetadata(directory, attachment);
                return attachment;
            } catch (IOException e) { throw new UncheckedIOException("保存会话附件失败", e); }
        }
    }

    @Override public List<SessionAttachment> list(String conversationId) {
        synchronized (lock(conversationId)) {
            Path directory = session(conversationId);
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return List.of();
            try (var paths = Files.list(directory)) {
                var result = new ArrayList<SessionAttachment>();
                for (Path child : paths.filter(path -> path.getFileName().toString().matches("[0-9a-f]{32}"))
                        .filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)).toList()) {
                    Path metadata = child.resolve("metadata.json");
                    if (Files.isRegularFile(metadata, LinkOption.NOFOLLOW_LINKS)) {
                        result.add(mapper.readValue(metadata.toFile(), SessionAttachment.class));
                    }
                }
                return result.stream().sorted(Comparator.comparing(SessionAttachment::createdAt)).toList();
            } catch (IOException e) { throw new UncheckedIOException("读取会话附件失败", e); }
        }
    }

    @Override public byte[] original(String conversationId, String id) {
        synchronized (lock(conversationId)) {
            Path directory = existing(conversationId, id);
            try { return Files.readAllBytes(directory.resolve("original.bin")); }
            catch (IOException e) { throw new UncheckedIOException(e); }
        }
    }

    @Override public String text(String conversationId, String id) {
        synchronized (lock(conversationId)) {
            Path directory = existing(conversationId, id);
            try { return Files.readString(directory.resolve("text.txt"), StandardCharsets.UTF_8); }
            catch (IOException e) { throw new UncheckedIOException(e); }
        }
    }

    @Override public void complete(String conversationId, SessionAttachment attachment, String text) {
        synchronized (lock(conversationId)) {
            Path directory = item(conversationId, attachment.id());
            if (!Files.exists(directory.resolve("metadata.json"))) return; // Deleted while parsing.
            try {
                Files.writeString(directory.resolve("text.txt"), text, StandardCharsets.UTF_8);
                writeMetadata(directory, attachment.parsed(text));
            } catch (IOException e) { throw new UncheckedIOException(e); }
        }
    }

    @Override public void fail(String conversationId, SessionAttachment attachment, String reason) {
        synchronized (lock(conversationId)) {
            Path directory = item(conversationId, attachment.id());
            if (!Files.exists(directory.resolve("metadata.json"))) return;
            try { writeMetadata(directory, attachment.failed(reason)); }
            catch (IOException e) { throw new UncheckedIOException(e); }
        }
    }

    @Override public void delete(String conversationId, String id) {
        synchronized (lock(conversationId)) {
            Path directory = existing(conversationId, id);
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            } catch (IOException e) { throw new UncheckedIOException("删除会话附件失败", e); }
        }
    }

    @Override public void clear(String conversationId) {
        synchronized (lock(conversationId)) {
            for (var attachment : list(conversationId)) delete(conversationId, attachment.id());
        }
    }

    @Override public boolean isPrivate(String conversationId) {
        return Files.isRegularFile(session(conversationId).resolve(".private"), LinkOption.NOFOLLOW_LINKS);
    }

    @Override public void recoverPending() {
        if (!Files.exists(root)) return;
        try (var paths = Files.find(root, 4, (path, attributes) -> attributes.isRegularFile()
                && path.getFileName().toString().equals("metadata.json"))) {
            for (Path path : paths.toList()) {
                SessionAttachment attachment = mapper.readValue(path.toFile(), SessionAttachment.class);
                if ("PARSING".equals(attachment.status())) {
                    writeMetadata(path.getParent(), attachment.failed("服务重启导致解析中断，请删除附件后重新上传"));
                }
            }
        } catch (IOException e) { throw new UncheckedIOException("恢复会话附件失败", e); }
    }

    private Path session(String conversationId) {
        if (!ConversationScope.validStorageId(conversationId)) throw new IllegalArgumentException("会话 ID 无效");
        String owner = ConversationScope.storageScope(conversationId).ownerId();
        try {
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(conversationId.getBytes(StandardCharsets.UTF_8)));
            return root.resolve(owner).resolve(hash);
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private Path item(String conversationId, String id) {
        if (id == null || !id.matches("[0-9a-f]{32}")) throw new AttachmentNotFoundException();
        return session(conversationId).resolve(id);
    }
    private Path existing(String conversationId, String id) {
        Path directory = item(conversationId, id);
        if (!Files.isRegularFile(directory.resolve("metadata.json"), LinkOption.NOFOLLOW_LINKS)) throw new AttachmentNotFoundException();
        return directory;
    }
    private Object lock(String conversationId) { return locks[Math.floorMod(conversationId.hashCode(), locks.length)]; }

    private void writeMetadata(Path directory, SessionAttachment attachment) throws IOException {
        // Windows packaged-app temporary directories can be junctions to a different volume.
        // Resolve both move endpoints together so ATOMIC_MOVE targets the actual filesystem.
        directory = directory.toRealPath();
        Path temporary = Files.createTempFile(directory, "metadata-", ".tmp");
        try {
            mapper.writeValue(temporary.toFile(), attachment);
            try {
                Files.move(temporary, directory.resolve("metadata.json"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, directory.resolve("metadata.json"), StandardCopyOption.REPLACE_EXISTING);
            }
        } finally { Files.deleteIfExists(temporary); }
    }
}
