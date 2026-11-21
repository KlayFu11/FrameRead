package com.example.server.service;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

final class UploadTempFiles implements AutoCloseable {
    private final Path directory;
    private final FileChannel owner;
    private final FileLock lock;

    UploadTempFiles(String configuredRoot) throws IOException {
        Path root = Path.of(configuredRoot).toAbsolutePath().normalize();
        Files.createDirectories(root);
        if (Files.isSymbolicLink(root)) throw new IOException("Upload temp root must not be a symbolic link");
        // 仅回收带 owner 文件且不再持锁的实例，避免删除其他进程正在使用的合并文件。
        try (var entries = Files.list(root)) { for (Path entry : entries.toList()) recover(entry); }
        directory = Files.createDirectory(root.resolve(UUID.randomUUID().toString()));
        owner = FileChannel.open(directory.resolve(".owner"), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        lock = owner.lock();
    }

    Path create(String uploadId, String token) throws IOException {
        return Files.createTempFile(directory, uploadId + "-" + token + "-", ".merge");
    }

    private static void recover(Path directory) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) ||
                !directory.getFileName().toString().matches("[0-9a-f-]{36}") ||
                !Files.isRegularFile(directory.resolve(".owner"), LinkOption.NOFOLLOW_LINKS)) return;
        try (FileChannel channel = FileChannel.open(directory.resolve(".owner"), StandardOpenOption.WRITE)) {
            try (FileLock recovered = channel.tryLock()) {
                if (recovered == null) return;
                deleteContents(directory);
            } catch (OverlappingFileLockException active) { return; }
        }
        Files.deleteIfExists(directory.resolve(".owner"));
        Files.deleteIfExists(directory);
    }

    private static void deleteContents(Path directory) throws IOException {
        try (var entries = Files.list(directory)) {
            for (Path entry : entries.toList()) {
                if (!entry.getFileName().toString().equals(".owner") &&
                        !Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(entry);
            }
        }
    }

    @Override public void close() throws IOException {
        deleteContents(directory);
        lock.release();
        owner.close();
        Files.deleteIfExists(directory.resolve(".owner"));
        Files.deleteIfExists(directory);
    }
}
