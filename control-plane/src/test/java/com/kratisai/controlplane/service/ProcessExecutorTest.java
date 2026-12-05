package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class ProcessExecutorTest {

    @Test
    void executeCapturesMergedOutputAndExitCode() throws Exception {
        ProcessExecutor executor = new ProcessExecutor();

        ProcessExecutor.ProcessResult result =
                executor.execute(List.of("sh", "-c", "echo out; echo err >&2; exit 3"), null, null);

        assertThat(result.exitCode()).isEqualTo(3);
        assertThat(new String(result.output(), StandardCharsets.UTF_8))
                .contains("out")
                .contains("err");
    }

    @Test
    void executeKillsTheChildAndIncludesPartialOutputOnTimeout() {
        ProcessExecutor executor = new ProcessExecutor(Duration.ofMillis(250));

        assertThatThrownBy(() -> executor.execute(List.of("sh", "-c", "echo diagnostic; exec sleep 30"), null, null))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("timed out")
                .hasMessageContaining("diagnostic");
    }

    @Test
    void executeDoesNotBlockWhenADescendantOutlivesTheChildAndHoldsStdout() throws Exception {
        ProcessExecutor executor = new ProcessExecutor();
        long start = System.nanoTime();

        ProcessExecutor.ProcessResult result =
                executor.execute(List.of("sh", "-c", "echo done; sleep 10 &"), null, null);

        Duration elapsed = Duration.ofNanos(System.nanoTime() - start);
        assertThat(result.exitCode()).isZero();
        assertThat(new String(result.output(), StandardCharsets.UTF_8)).contains("done");
        assertThat(elapsed)
                .as("the background sleep inherits stdout but must not block output capture")
                .isLessThan(Duration.ofSeconds(5));
    }
}
