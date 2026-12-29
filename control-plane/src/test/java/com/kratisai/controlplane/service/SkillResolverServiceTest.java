package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.config.InstanceProperties;
import com.kratisai.controlplane.model.SkillScope;
import com.kratisai.controlplane.model.TeamSkill;
import com.kratisai.controlplane.repository.TeamSkillRepository;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SkillResolverServiceTest {

    private static final UUID TEAM_ID = UUID.fromString("11111111-2222-3333-4444-555555555555");

    @TempDir
    Path directory;

    private Path installationDirectory;
    private TeamSkillRepository teamSkillRepository;
    private SkillResolverService resolver;

    @BeforeEach
    void setUp() {
        installationDirectory = directory.resolve("installation");
        teamSkillRepository = mock(TeamSkillRepository.class);
        InstanceProperties properties = new InstanceProperties();
        properties.setSkillsDirectory(installationDirectory.toString());
        resolver = new SkillResolverService(properties, teamSkillRepository, new SkillFrontmatterParser());
    }

    @Test
    void teamSkillOverridesInstallation() throws Exception {
        writeSkill(installationDirectory.resolve("agent/deploy"), "deploy", "Installation deploy");
        when(teamSkillRepository.findByTeamIdAndEnabledTrueAndScope(TEAM_ID, SkillScope.AGENT))
                .thenReturn(List.of(teamSkill("deploy", "Team deploy", SkillScope.AGENT)));

        assertThat(resolver.resolveCatalog(TEAM_ID, SkillScope.AGENT))
                .singleElement()
                .satisfies(skill -> {
                    assertThat(skill.source()).isEqualTo(SkillSource.TEAM);
                    assertThat(skill.description()).isEqualTo("Team deploy");
                });
    }

    @Test
    void disabledTeamSkillFallsBackToInstallation() throws Exception {
        writeSkill(installationDirectory.resolve("agent/lint"), "lint", "Installation lint");
        when(teamSkillRepository.findByTeamIdAndEnabledTrueAndScope(TEAM_ID, SkillScope.AGENT))
                .thenReturn(List.of());

        assertThat(resolver.resolveCatalog(TEAM_ID, SkillScope.AGENT))
                .singleElement()
                .satisfies(skill -> {
                    assertThat(skill.source()).isEqualTo(SkillSource.INSTALLATION);
                    assertThat(skill.description()).isEqualTo("Installation lint");
                });
    }

    @Test
    void installationAndTeamSourcesAreAllReturnedSorted() throws Exception {
        writeSkill(installationDirectory.resolve("agent/installation-skill"), "installation-skill", "Install");
        when(teamSkillRepository.findByTeamIdAndEnabledTrueAndScope(TEAM_ID, SkillScope.AGENT))
                .thenReturn(List.of(teamSkill("team-skill", "Team", SkillScope.AGENT)));

        assertThat(resolver.resolveCatalog(TEAM_ID, SkillScope.AGENT))
                .extracting(SkillDefinition::name)
                .containsExactly("installation-skill", "team-skill");
    }

    @Test
    void nullTeamResolvesInstallationSkillsWithoutTeamLookup() throws Exception {
        writeSkill(installationDirectory.resolve("agent/lint"), "lint", "Installation lint");

        assertThat(resolver.resolveCatalog(null, SkillScope.AGENT))
                .extracting(SkillDefinition::name)
                .containsExactly("lint");
        verifyNoInteractions(teamSkillRepository);
    }

    @Test
    void missingInstallationDirectoryIsEmpty() {
        when(teamSkillRepository.findByTeamIdAndEnabledTrueAndScope(TEAM_ID, SkillScope.AGENT))
                .thenReturn(List.of());

        assertThat(resolver.resolveCatalog(TEAM_ID, SkillScope.AGENT)).isEmpty();
    }

    @Test
    void malformedInstallationSkillIsSkipped() throws Exception {
        writeSkill(installationDirectory.resolve("agent/valid"), "valid", "Valid");
        Path broken = Files.createDirectories(installationDirectory.resolve("agent/broken"));
        Files.writeString(broken.resolve("SKILL.md"), "# no frontmatter");
        when(teamSkillRepository.findByTeamIdAndEnabledTrueAndScope(TEAM_ID, SkillScope.AGENT))
                .thenReturn(List.of());

        assertThat(resolver.resolveCatalog(TEAM_ID, SkillScope.AGENT))
                .extracting(SkillDefinition::name)
                .containsExactly("valid");
    }

    @Test
    void installationDirectoryNameMismatchIsSkipped() throws Exception {
        writeSkill(installationDirectory.resolve("agent/lint"), "other", "Mismatched");
        when(teamSkillRepository.findByTeamIdAndEnabledTrueAndScope(TEAM_ID, SkillScope.AGENT))
                .thenReturn(List.of());

        assertThat(resolver.resolveCatalog(TEAM_ID, SkillScope.AGENT)).isEmpty();
    }

    @Test
    void installationFlatSkillIsResolvedToItsFile() throws Exception {
        Files.createDirectories(installationDirectory.resolve("agent"));
        Path flat = installationDirectory.resolve("agent/deploy.md");
        Files.writeString(flat, "---\nname: deploy\ndescription: Deploy\n---\n");
        when(teamSkillRepository.findByTeamIdAndEnabledTrueAndScope(TEAM_ID, SkillScope.AGENT))
                .thenReturn(List.of());

        assertThat(resolver.resolveCatalog(TEAM_ID, SkillScope.AGENT))
                .singleElement()
                .satisfies(skill -> {
                    assertThat(skill.source()).isEqualTo(SkillSource.INSTALLATION);
                    assertThat(skill.path()).isEqualTo(flat);
                });
    }

    @Test
    void discoveriesDirectoryWithoutSkillFileIsNotCatalogued() throws Exception {
        writeSkill(installationDirectory.resolve("agent/a-skill"), "a-skill", "Directory skill");
        Files.createDirectories(installationDirectory.resolve("agent/_discoveries"));
        Files.writeString(installationDirectory.resolve("agent/_discoveries").resolve("README.md"), "# Prose only\n");
        Path flat = installationDirectory.resolve("agent/b-skill.md");
        Files.writeString(flat, "---\nname: b-skill\ndescription: Flat skill\n---\n");
        when(teamSkillRepository.findByTeamIdAndEnabledTrueAndScope(TEAM_ID, SkillScope.AGENT))
                .thenReturn(List.of());

        assertThat(resolver.resolveCatalog(TEAM_ID, SkillScope.AGENT))
                .extracting(SkillDefinition::name)
                .containsExactly("a-skill", "b-skill");
    }

    @Test
    void teamSkillWithInvalidMetadataIsSkipped() {
        when(teamSkillRepository.findByTeamIdAndEnabledTrueAndScope(TEAM_ID, SkillScope.AGENT))
                .thenReturn(List.of(
                        teamSkill("Bad_Name", "Team", SkillScope.AGENT),
                        teamSkill("valid", "Team valid", SkillScope.AGENT)));

        assertThat(resolver.resolveCatalog(TEAM_ID, SkillScope.AGENT))
                .extracting(SkillDefinition::name)
                .containsExactly("valid");
    }

    @Test
    void nestedInstallationLayoutIsolatesScopesAndSharesSharedSkills() throws Exception {
        writeSkill(installationDirectory.resolve("shared/common-skill"), "common-skill", "Shared");
        writeSkill(installationDirectory.resolve("planning/planner-skill"), "planner-skill", "Planning only");
        writeSkill(installationDirectory.resolve("agent/agent-skill"), "agent-skill", "Agent only");
        when(teamSkillRepository.findByTeamIdAndEnabledTrueAndScope(TEAM_ID, SkillScope.AGENT))
                .thenReturn(List.of());
        when(teamSkillRepository.findByTeamIdAndEnabledTrueAndScope(TEAM_ID, SkillScope.PLANNING))
                .thenReturn(List.of());

        assertThat(resolver.resolveCatalog(TEAM_ID, SkillScope.PLANNING))
                .extracting(SkillDefinition::name)
                .containsExactly("common-skill", "planner-skill");
        assertThat(resolver.resolveCatalog(TEAM_ID, SkillScope.AGENT))
                .extracting(SkillDefinition::name)
                .containsExactly("agent-skill", "common-skill");
    }

    @Test
    void teamSkillsAreIsolatedByScope() {
        when(teamSkillRepository.findByTeamIdAndEnabledTrueAndScope(TEAM_ID, SkillScope.AGENT))
                .thenReturn(List.of(teamSkill("agent-team-skill", "Agent team skill", SkillScope.AGENT)));
        when(teamSkillRepository.findByTeamIdAndEnabledTrueAndScope(TEAM_ID, SkillScope.PLANNING))
                .thenReturn(List.of(teamSkill("planning-team-skill", "Planning team skill", SkillScope.PLANNING)));

        assertThat(resolver.resolveCatalog(TEAM_ID, SkillScope.AGENT))
                .extracting(SkillDefinition::name)
                .containsExactly("agent-team-skill");
        assertThat(resolver.resolveCatalog(TEAM_ID, SkillScope.PLANNING))
                .extracting(SkillDefinition::name)
                .containsExactly("planning-team-skill");
    }

    @Test
    void missingPlanningDirectoryReturnsEmptyCatalog() throws Exception {
        writeSkill(installationDirectory.resolve("agent/agent-skill"), "agent-skill", "Agent only");
        when(teamSkillRepository.findByTeamIdAndEnabledTrueAndScope(TEAM_ID, SkillScope.PLANNING))
                .thenReturn(List.of());

        assertThat(resolver.resolveCatalog(TEAM_ID, SkillScope.PLANNING)).isEmpty();
    }

    @Test
    void scopeIsRequired() {
        assertThatThrownBy(this::resolveWithNullScope)
                .isInstanceOf(NullPointerException.class)
                .hasMessage("scope is required");
    }

    @SuppressFBWarnings("NP_NULL_PARAM_DEREF_ALL_TARGETS_DANGEROUS")
    private void resolveWithNullScope() {
        resolver.resolveCatalog(TEAM_ID, null);
    }

    private static void writeSkill(Path directory, String name, String description) throws Exception {
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("SKILL.md"), """
                ---
                name: %s
                description: %s
                ---

                # %s
                """.formatted(name, description, name));
    }

    private static TeamSkill teamSkill(String name, String description, SkillScope scope) {
        TeamSkill skill = new TeamSkill();
        skill.setName(name);
        skill.setDescription(description);
        skill.setBlobPath("skills/teams/" + TEAM_ID + "/" + name + ".tar.gz");
        skill.setChecksumSha256("a".repeat(64));
        skill.setEnabled(true);
        skill.setScope(scope);
        return skill;
    }
}
