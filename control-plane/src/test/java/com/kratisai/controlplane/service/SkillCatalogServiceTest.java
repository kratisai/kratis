package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.model.SkillScope;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SkillCatalogServiceTest {

    private static final UUID TEAM_ID = UUID.fromString("11111111-2222-3333-4444-555555555555");

    @TempDir
    Path directory;

    private SkillResolverService skillResolverService;
    private BlobStorageService blobStorageService;
    private SkillCatalogService service;
    private SkillArchiveService archiveService;

    @BeforeEach
    void setUp() {
        skillResolverService = mock(SkillResolverService.class);
        blobStorageService = mock(BlobStorageService.class);
        archiveService = new SkillArchiveService();
        service = new SkillCatalogService(skillResolverService, blobStorageService);
    }

    @Test
    void listDelegatesToResolverWithScope() {
        List<SkillDefinition> skills = List.of(installationSkill("lint", directory));
        when(skillResolverService.resolveCatalog(TEAM_ID, SkillScope.PLANNING)).thenReturn(skills);

        assertThat(service.list(TEAM_ID, SkillScope.PLANNING)).isEqualTo(skills);
        verify(skillResolverService).resolveCatalog(TEAM_ID, SkillScope.PLANNING);
    }

    @Test
    void listReturnsEmptyWhenResolverFails() {
        when(skillResolverService.resolveCatalog(TEAM_ID, SkillScope.PLANNING))
                .thenThrow(new IllegalStateException("database unavailable"));

        assertThat(service.list(TEAM_ID, SkillScope.PLANNING)).isEmpty();
    }

    @Test
    void readsInstallationDirectorySkill() throws Exception {
        Path skillDirectory = Files.createDirectories(directory.resolve("writing-a-spec"));
        String content = "---\nname: writing-a-spec\ndescription: Writes specs\n---\n\n# Rules\n";
        Files.writeString(skillDirectory.resolve("SKILL.md"), content);

        assertThat(service.readInstructions(installationSkill("writing-a-spec", skillDirectory)))
                .contains(content);
    }

    @Test
    void readsInstallationFlatFileSkill() throws Exception {
        Path skillFile = directory.resolve("deploy.md");
        String content = "---\nname: deploy\ndescription: Deploys\n---\n";
        Files.writeString(skillFile, content);

        assertThat(service.readInstructions(installationSkill("deploy", skillFile)))
                .contains(content);
    }

    @Test
    void readsTeamSkillFromTarGzBlob() throws Exception {
        String content = "---\nname: team-skill\ndescription: Team skill\n---\n\n# Team rules\n";
        Path source = Files.createDirectories(directory.resolve("team"));
        Files.writeString(source.resolve("SKILL.md"), content);
        byte[] archive = archiveService.createArchive(source);
        String blobPath = "skills/teams/" + TEAM_ID + "/team-skill.tar.gz";
        when(blobStorageService.getObjectBytes(blobPath)).thenReturn(archive);

        assertThat(service.readInstructions(teamSkill("team-skill", blobPath))).contains(content);
    }

    @Test
    void readsRootSkillFileInsteadOfNestedEntry() throws Exception {
        String content = "---\nname: nested\ndescription: Root skill\n---\n";
        Path source = Files.createDirectories(directory.resolve("nested-source"));
        Path examples = Files.createDirectories(source.resolve("Examples"));
        Files.writeString(examples.resolve("SKILL.md"), "nested instructions");
        Files.writeString(source.resolve("SKILL.md"), content);
        byte[] archive = archiveService.createArchive(source);
        String blobPath = "skills/teams/" + TEAM_ID + "/nested.tar.gz";
        when(blobStorageService.getObjectBytes(blobPath)).thenReturn(archive);

        assertThat(service.readInstructions(teamSkill("nested", blobPath))).contains(content);
    }

    @Test
    void ignoresNestedSkillFileWhenRootIsMissing() throws Exception {
        Path source = Files.createDirectories(directory.resolve("only-nested"));
        Path examples = Files.createDirectories(source.resolve("Examples"));
        Files.writeString(examples.resolve("SKILL.md"), "nested instructions");
        byte[] archive = archiveService.createArchive(source);
        String blobPath = "skills/teams/" + TEAM_ID + "/only-nested.tar.gz";
        when(blobStorageService.getObjectBytes(blobPath)).thenReturn(archive);

        assertThat(service.readInstructions(teamSkill("only-nested", blobPath))).isEmpty();
    }

    @Test
    void truncatesTeamSkillInstructionsAt40000Characters() throws Exception {
        String content = "y".repeat(40_001);
        Path source = Files.createDirectories(directory.resolve("large-team"));
        Files.writeString(source.resolve("SKILL.md"), content);
        byte[] archive = archiveService.createArchive(source);
        String blobPath = "skills/teams/" + TEAM_ID + "/large-team.tar.gz";
        when(blobStorageService.getObjectBytes(blobPath)).thenReturn(archive);

        String instructions =
                service.readInstructions(teamSkill("large-team", blobPath)).orElseThrow();

        assertThat(instructions).isEqualTo("y".repeat(40_000) + "\n[truncated]");
    }

    @Test
    void truncatesInstructionsAt40000Characters() throws Exception {
        String content = "x".repeat(40_001);
        Path skillFile = directory.resolve("large.md");
        Files.writeString(skillFile, content);

        String instructions =
                service.readInstructions(installationSkill("large", skillFile)).orElseThrow();

        assertThat(instructions).isEqualTo("x".repeat(40_000) + "\n[truncated]");
    }

    @Test
    void unreadableInstallationSkillReturnsEmpty() {
        assertThat(service.readInstructions(installationSkill("missing", directory.resolve("missing-skill"))))
                .isEmpty();
    }

    @Test
    void unreadableTeamSkillReturnsEmpty() {
        String blobPath = "skills/teams/" + TEAM_ID + "/missing.tar.gz";
        when(blobStorageService.getObjectBytes(blobPath)).thenThrow(new IllegalStateException("blob missing"));

        assertThat(service.readInstructions(teamSkill("missing", blobPath))).isEmpty();
    }

    @Test
    void teamArchiveWithoutSkillFileReturnsEmpty() throws Exception {
        Path source = Files.createDirectories(directory.resolve("empty"));
        Files.writeString(source.resolve("README.md"), "# Not a skill");
        String blobPath = "skills/teams/" + TEAM_ID + "/empty.tar.gz";
        when(blobStorageService.getObjectBytes(blobPath)).thenReturn(archiveService.createArchive(source));

        assertThat(service.readInstructions(teamSkill("empty", blobPath))).isEmpty();
    }

    @Test
    void formatsEmptyCatalogAsEmptyString() {
        assertThat(service.formatCatalogForPrompt(List.of())).isEmpty();
    }

    @Test
    void formatsPopulatedCatalogAsMarkdownLines() {
        String catalog = service.formatCatalogForPrompt(
                List.of(installationSkill("deploy", directory), installationSkill("lint", directory)));

        assertThat(catalog)
                .contains("## Available Skills")
                .contains("- **deploy**: Deploy skill")
                .contains("- **lint**: Lint skill");
    }

    private static SkillDefinition installationSkill(String name, Path path) {
        String description =
                name.equals("deploy") ? "Deploy skill" : name.equals("lint") ? "Lint skill" : "Skill description";
        return new SkillDefinition(name, description, path, SkillSource.INSTALLATION);
    }

    private static SkillDefinition teamSkill(String name, String blobPath) {
        return new SkillDefinition(name, "Team skill", Path.of(blobPath), SkillSource.TEAM);
    }
}
