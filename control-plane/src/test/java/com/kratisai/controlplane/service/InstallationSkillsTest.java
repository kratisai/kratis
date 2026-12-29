package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.kratisai.controlplane.model.SkillScope;
import com.kratisai.controlplane.service.SkillFrontmatterParser.ParsedSkill;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class InstallationSkillsTest {

    private static final int SKILL_LINE_LIMIT = 100;
    private static final Path SKILLS_ROOT = Path.of("skills");
    private static final List<Path> SCOPE_DIRECTORIES =
            List.of(SKILLS_ROOT.resolve("planning"), SKILLS_ROOT.resolve("agent"), SKILLS_ROOT.resolve("shared"));

    private final SkillFrontmatterParser parser = new SkillFrontmatterParser();

    @Test
    void shippedInstallationSkillsMatchTheStrictFrontmatterContract() throws Exception {
        List<Path> files = shippedSkillFiles();
        assertThat(files).isNotEmpty();
        for (Path skillFile : files) {
            ParsedSkill parsed = parser.parseStrict(skillFile);
            assertThat(parsed.name()).isNotBlank();
            assertThat(parsed.description()).isNotBlank();
            assertThat(parsed.description().length())
                    .as("Description of %s must fit the contract", skillFile)
                    .isLessThanOrEqualTo(SkillDefinition.MAX_DESCRIPTION_LENGTH);
        }
    }

    @Test
    void shippedInstallationSkillsStayUnderTheLineLimit() throws Exception {
        for (Path skillFile : shippedSkillFiles()) {
            long lines = Files.lines(skillFile).count();
            assertThat(lines)
                    .as("Skill file %s must stay under %d lines", skillFile, SKILL_LINE_LIMIT)
                    .isLessThan(SKILL_LINE_LIMIT);
        }
    }

    @Test
    void shippedInstallationSkillsUseValidFrontmatterSyntax() throws Exception {
        for (Path skillFile : shippedSkillFiles()) {
            String content = Files.readString(skillFile);
            assertThat(content)
                    .as("Skill file %s must start with YAML frontmatter", skillFile)
                    .startsWith("---\n");
            int closing = content.indexOf("\n---", 4);
            assertThat(closing)
                    .as("Skill file %s must close its frontmatter with a --- line", skillFile)
                    .isGreaterThan(4);
        }
    }

    @Test
    void shippedInstallationSkillsDoNotNameTheInternalSwitch() throws Exception {
        for (Path skillFile : shippedSkillFiles()) {
            String content = Files.readString(skillFile);
            assertThat(content)
                    .as("Skill file %s must not name the internal switch", skillFile)
                    .doesNotContain("Auto CI");
        }
    }

    @Test
    void everyShippedFileLivesInAScopeDirectory() throws Exception {
        try (Stream<Path> all = Files.walk(SKILLS_ROOT)) {
            List<Path> files = all.filter(Files::isRegularFile).toList();
            assertThat(files).isNotEmpty();
            for (Path file : files) {
                assertThat(isUnderScopeDirectory(file))
                        .as("File %s must live under planning/, agent/, or shared/", file)
                        .isTrue();
            }
        }
        try (Stream<Path> topLevel = Files.list(SKILLS_ROOT)) {
            assertThat(topLevel.map(path -> SKILLS_ROOT.relativize(path).toString()))
                    .containsExactlyInAnyOrder("planning", "agent", "shared");
        }
    }

    @Test
    void everySkillScopeHasAShippedDirectory() throws Exception {
        List<Path> allSkills = shippedSkillFiles();
        for (SkillScope scope : SkillScope.values()) {
            Path directory = SKILLS_ROOT.resolve(scopeDirectory(scope));
            assertThat(directory)
                    .as("Scope %s needs directory %s", scope, directory)
                    .isDirectory();
            assertThat(allSkills)
                    .as("Scope %s must hold at least one shipped skill", scope)
                    .anyMatch(skillFile -> skillFile.startsWith(directory));
        }
    }

    @Test
    void writingASpecSkillForbidsOpenOptions() throws Exception {
        String content = Files.readString(SKILLS_ROOT.resolve("planning/writing-a-spec.md"));
        assertThat(content)
                .contains("options")
                .contains("DOCUMENT")
                .contains("sandbox-playwright-e2e")
                .contains("kratis-share attachment")
                .contains("sandbox-share-with-user")
                .contains("list_repositories");
    }

    private static String scopeDirectory(SkillScope scope) {
        return switch (scope) {
            case PLANNING -> "planning";
            case AGENT -> "agent";
        };
    }

    private static boolean isUnderScopeDirectory(Path path) {
        return SCOPE_DIRECTORIES.stream().anyMatch(path::startsWith);
    }

    private static List<Path> shippedSkillFiles() throws IOException {
        try (Stream<Path> all = Files.walk(SKILLS_ROOT)) {
            return all.filter(Files::isRegularFile)
                    .filter(InstallationSkillsTest::isSkillFile)
                    .sorted()
                    .toList();
        }
    }

    private static boolean isSkillFile(Path path) {
        Path fileName = path.getFileName();
        Path parent = path.getParent();
        if (fileName == null || parent == null) {
            return false;
        }
        String name = fileName.toString();
        if (name.equals("SKILL.md")) {
            return true;
        }
        return name.endsWith(".md") && SCOPE_DIRECTORIES.contains(parent);
    }
}
