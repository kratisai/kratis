package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.kratisai.controlplane.service.SkillFrontmatterParser.ParsedSkill;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class InstallationSkillsTest {

    private static final int SKILL_LINE_LIMIT = 100;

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

    private static List<Path> shippedSkillFiles() throws IOException {
        try (Stream<Path> all = Files.walk(Path.of("skills"))) {
            return all.filter(Files::isRegularFile)
                    .filter(InstallationSkillsTest::isSkillFile)
                    .sorted()
                    .toList();
        }
    }

    private static boolean isSkillFile(Path path) {
        Path fileName = path.getFileName();
        if (fileName == null) {
            return false;
        }
        String name = fileName.toString();
        if (name.equals("SKILL.md")) {
            return true;
        }
        // Single-file skills sit directly under skills/ (e.g. adding-a-skill.md).
        return Path.of("skills").equals(path.getParent()) && name.endsWith(".md");
    }
}
