package com.kratisai.controlplane.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Guards the contract between the container image's ENV declarations and application.properties.
 * Spring's relaxed binding only applies when the env name matches the bound property path; every
 * Dockerfile ENV must therefore be read through an explicit {@code ${NAME:default}} placeholder.
 */
class ContainerImageEnvConfigTest {

    private static final Pattern ENV_LINE = Pattern.compile("^ENV\\s+(KRATIS_[A-Z0-9_]+)=");

    @Test
    void everyDockerfileKratisEnvVar_isHonouredByApplicationProperties() throws IOException {
        Path repoRoot = findRepoRoot();
        Properties props = new Properties();
        try (InputStream in =
                Files.newInputStream(repoRoot.resolve("control-plane/src/main/resources/application.properties"))) {
            props.load(in);
        }

        List<String> dockerfileEnvs;
        try (var lines = Files.lines(repoRoot.resolve("build/Dockerfile.control-plane"))) {
            dockerfileEnvs = lines.map(ENV_LINE::matcher)
                    .filter(Matcher::find)
                    .map(matcher -> matcher.group(1))
                    .toList();
        }

        assertThat(dockerfileEnvs)
                .as("control-plane image should declare the parser binaries it installs")
                .contains("KRATIS_PARSER_BINARY_PATH", "KRATIS_SCC_BINARY_PATH", "KRATIS_SYFT_PATH");

        for (String env : dockerfileEnvs) {
            boolean referenced = props.stringPropertyNames().stream()
                    .anyMatch(key -> props.getProperty(key).contains("${" + env + ":"));
            assertThat(referenced)
                    .as(
                            "Dockerfile sets %s but application.properties never reads ${%s:...}; "
                                    + "the image value would be ignored and the in-repo default path used",
                            env, env)
                    .isTrue();
        }
    }

    private static Path findRepoRoot() {
        Path dir = Path.of("").toAbsolutePath();
        for (int i = 0; i < 6; i++) {
            if (Files.isRegularFile(dir.resolve("build/Dockerfile.control-plane"))
                    && Files.isRegularFile(dir.resolve("control-plane/src/main/resources/application.properties"))) {
                return dir;
            }
            dir = dir.getParent();
            if (dir == null) {
                break;
            }
        }
        throw new IllegalStateException("Could not locate repository root from working directory "
                + Path.of("").toAbsolutePath());
    }
}
