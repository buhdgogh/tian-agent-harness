package com.tianaiagent.infrastructure.adapter.repository.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianaiagent.domain.agent.adapter.repository.HarnessRevisionRepository;
import com.tianaiagent.domain.agent.model.entity.HarnessRevisionEntity.State;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.function.UnaryOperator;

/** Atomic per-account snapshots; one backend writer, like the other file-backed workspace stores. */
public final class FileHarnessRevisionRepository implements HarnessRevisionRepository {
    private final Path directory;
    private final ObjectMapper mapper;
    private final Object[] locks = java.util.stream.IntStream.range(0, 64).mapToObj(i -> new Object()).toArray();

    public FileHarnessRevisionRepository(Path directory, ObjectMapper mapper) {
        this.directory = directory.toAbsolutePath().normalize();
        this.mapper = mapper;
    }

    @Override public State read(String ownerId) {
        synchronized (lock(ownerId)) { return load(file(ownerId)); }
    }

    @Override public State update(String ownerId, UnaryOperator<State> change) {
        synchronized (lock(ownerId)) {
            Path file = file(ownerId);
            State next = change.apply(load(file));
            try {
                Files.createDirectories(directory);
                Path temporary = Files.createTempFile(directory, ".harness-", ".tmp");
                try {
                    Files.write(temporary, mapper.writeValueAsBytes(next));
                    try { Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
                    catch (AtomicMoveNotSupportedException ignored) { Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING); }
                } finally { Files.deleteIfExists(temporary); }
                return next;
            } catch (IOException failure) { throw new UncheckedIOException("保存 Harness 版本失败", failure); }
        }
    }

    private State load(Path file) {
        if (!Files.exists(file)) return State.initial();
        try { return mapper.readValue(Files.readAllBytes(file), State.class); }
        catch (IOException failure) { throw new UncheckedIOException("读取 Harness 版本失败", failure); }
    }

    private Object lock(String owner) {
        if (owner == null || owner.isBlank() || owner.length() > 256) throw new IllegalArgumentException("账号无效");
        return locks[Math.floorMod(owner.hashCode(), locks.length)];
    }

    private Path file(String owner) {
        try {
            return directory.resolve(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(owner.getBytes(StandardCharsets.UTF_8))) + ".json");
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
