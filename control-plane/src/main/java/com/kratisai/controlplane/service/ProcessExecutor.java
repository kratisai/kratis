package com.kratisai.controlplane.service;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

@Component
public class ProcessExecutor {

    private static final Duration DEFAULT_COMMAND_TIMEOUT = Duration.ofMinutes(15);
    private static final int MAX_DIAGNOSTIC_BYTES = 4096;

    private final Duration commandTimeout;

    public ProcessExecutor() {
        this(DEFAULT_COMMAND_TIMEOUT);
    }

    ProcessExecutor(Duration commandTimeout) {
        this.commandTimeout = commandTimeout;
    }

    public record ProcessResult(int exitCode, byte[] output) {}

    public ProcessResult execute(List<String> command, File directory) throws IOException, InterruptedException {
        return execute(command, directory, null);
    }

    public ProcessResult execute(List<String> command, File directory, Map<String, String> environment)
            throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command).directory(directory).redirectErrorStream(true);

        if (environment != null) {
            pb.environment().putAll(environment);
        }

        // Redirect to a file instead of a pipe: a descendant that inherits stdout can outlive the
        // direct child and keep a pipe open forever, which would block output capture even after
        // waitFor() returns.
        Path outputFile = Files.createTempFile("kratis-process-", ".log");
        try {
            pb.redirectOutput(outputFile.toFile());
            Process process = pb.start();
            if (!process.waitFor(commandTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
                String diagnostics = diagnosticTail(outputFile);
                throw new IOException("Command timed out after " + commandTimeout.toMillis() + " ms: "
                        + command.getFirst()
                        + (diagnostics.isEmpty() ? "" : "\nOutput:\n" + diagnostics));
            }
            return new ProcessResult(process.exitValue(), Files.readAllBytes(outputFile));
        } finally {
            deleteQuietly(outputFile);
        }
    }

    private static String diagnosticTail(Path outputFile) throws IOException {
        long size = Files.size(outputFile);
        if (size == 0) {
            return "";
        }
        int length = (int) Math.min(size, MAX_DIAGNOSTIC_BYTES);
        byte[] bytes = new byte[length];
        try (RandomAccessFile file = new RandomAccessFile(outputFile.toFile(), "r")) {
            file.seek(size - length);
            file.readFully(bytes);
        }
        return new String(bytes, StandardCharsets.UTF_8).strip();
    }

    private static void deleteQuietly(Path outputFile) {
        try {
            Files.deleteIfExists(outputFile);
        } catch (IOException ignored) {
            // A leftover temp file is harmless; do not mask a successful command result.
        }
    }
}
