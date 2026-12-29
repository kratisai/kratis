package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.api.restdto.TeamSkillResponse;
import com.kratisai.controlplane.api.restdto.UpdateTeamSkillRequest;
import com.kratisai.controlplane.model.SkillScope;
import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.model.TeamSkill;
import com.kratisai.controlplane.model.event.TeamEntityChangedEvent;
import com.kratisai.controlplane.model.event.TeamEntityType;
import com.kratisai.controlplane.repository.TeamRepository;
import com.kratisai.controlplane.repository.TeamSkillRepository;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.server.ResponseStatusException;

class TeamSkillServiceTest {

    private static final UUID TEAM_ID = UUID.fromString("11111111-2222-3333-4444-555555555555");
    private static final UUID USER_ID = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");

    @TempDir
    Path directory;

    private TeamSkillRepository teamSkillRepository;
    private TeamRepository teamRepository;
    private TeamService teamService;
    private BlobStorageService blobStorageService;
    private SkillArchiveService archiveService;
    private ApplicationEventPublisher eventPublisher;
    private TeamSkillService service;

    @BeforeEach
    void setUp() {
        teamSkillRepository = mock(TeamSkillRepository.class);
        teamRepository = mock(TeamRepository.class);
        teamService = mock(TeamService.class);
        blobStorageService = mock(BlobStorageService.class);
        archiveService = new SkillArchiveService();
        eventPublisher = mock(ApplicationEventPublisher.class);
        service = new TeamSkillService(
                teamSkillRepository,
                teamRepository,
                teamService,
                blobStorageService,
                archiveService,
                new SkillFrontmatterParser(),
                eventPublisher);
    }

    @Test
    void uploadValidatesFrontmatterStoresArchiveAndRecord() throws Exception {
        byte[] archive = skillArchive("lint", "Run lint");
        Team team = team();
        when(teamSkillRepository.findByTeamIdAndName(TEAM_ID, "lint")).thenReturn(Optional.empty());
        when(teamRepository.findById(TEAM_ID)).thenReturn(Optional.of(team));
        when(teamSkillRepository.save(any(TeamSkill.class))).thenAnswer(invocation -> {
            TeamSkill skill = invocation.getArgument(0);
            skill.setId(UUID.randomUUID());
            skill.setCreatedAt(Instant.now());
            skill.setUpdatedAt(Instant.now());
            return skill;
        });

        TeamSkillResponse response = service.uploadSkill(
                USER_ID,
                TEAM_ID,
                new MockMultipartFile("file", "lint.tar.gz", "application/gzip", archive),
                SkillScope.PLANNING);

        assertThat(response.name()).isEqualTo("lint");
        assertThat(response.description()).isEqualTo("Run lint");
        assertThat(response.enabled()).isTrue();
        assertThat(response.scope()).isEqualTo(SkillScope.PLANNING);
        verify(teamService).validateMembership(USER_ID, TEAM_ID);
        verify(eventPublisher).publishEvent(new TeamEntityChangedEvent(TEAM_ID, TeamEntityType.SKILLS));

        ArgumentCaptor<byte[]> content = ArgumentCaptor.forClass(byte[].class);
        verify(blobStorageService)
                .putObject(eq("skills/teams/" + TEAM_ID + "/lint.tar.gz"), content.capture(), eq("application/gzip"));
        assertThat(content.getValue()).isNotEmpty();
    }

    @Test
    void uploadRejectsPathTraversalArchive() throws Exception {
        byte[] archive = maliciousArchive("../../etc/passwd");
        MockMultipartFile file = new MockMultipartFile("file", "bad.tar.gz", "application/gzip", archive);

        assertThatThrownBy(() -> service.uploadSkill(USER_ID, TEAM_ID, file, SkillScope.AGENT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("path traversal");
        verify(blobStorageService, never()).putObject(any(), any(byte[].class), any());
    }

    @Test
    void uploadRejectsDuplicateName() throws Exception {
        when(teamSkillRepository.findByTeamIdAndName(TEAM_ID, "lint")).thenReturn(Optional.of(skill(TEAM_ID, "lint")));
        MockMultipartFile file =
                new MockMultipartFile("file", "lint.tar.gz", "application/gzip", skillArchive("lint", "Lint"));

        assertThatThrownBy(() -> service.uploadSkill(USER_ID, TEAM_ID, file, SkillScope.AGENT))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(
                                ((ResponseStatusException) e).getStatusCode().value())
                        .isEqualTo(409));
    }

    @Test
    void updateAppliesPartialChanges() {
        TeamSkill skill = skill(TEAM_ID, "lint");
        when(teamSkillRepository.findByTeamIdAndId(TEAM_ID, skill.getId())).thenReturn(Optional.of(skill));
        when(teamSkillRepository.save(skill)).thenReturn(skill);

        TeamSkillResponse response = service.updateSkill(
                USER_ID, TEAM_ID, skill.getId(), new UpdateTeamSkillRequest(false, SkillScope.PLANNING));

        assertThat(response.enabled()).isFalse();
        assertThat(response.scope()).isEqualTo(SkillScope.PLANNING);
        assertThat(response.description()).isEqualTo("Run lint");
        verify(eventPublisher).publishEvent(new TeamEntityChangedEvent(TEAM_ID, TeamEntityType.SKILLS));
    }

    @Test
    void updateWithoutScopeLeavesScopeUnchanged() {
        TeamSkill skill = skill(TEAM_ID, "lint");
        skill.setScope(SkillScope.PLANNING);
        when(teamSkillRepository.findByTeamIdAndId(TEAM_ID, skill.getId())).thenReturn(Optional.of(skill));
        when(teamSkillRepository.save(skill)).thenReturn(skill);

        TeamSkillResponse response =
                service.updateSkill(USER_ID, TEAM_ID, skill.getId(), new UpdateTeamSkillRequest(false, null));

        assertThat(response.scope()).isEqualTo(SkillScope.PLANNING);
    }

    @Test
    void uploadWithNullScopeDefaultsToAgent() throws Exception {
        byte[] archive = skillArchive("lint", "Run lint");
        when(teamSkillRepository.findByTeamIdAndName(TEAM_ID, "lint")).thenReturn(Optional.empty());
        when(teamRepository.findById(TEAM_ID)).thenReturn(Optional.of(team()));
        when(teamSkillRepository.save(any(TeamSkill.class))).thenAnswer(invocation -> {
            TeamSkill skill = invocation.getArgument(0);
            skill.setId(UUID.randomUUID());
            skill.setCreatedAt(Instant.now());
            skill.setUpdatedAt(Instant.now());
            return skill;
        });

        TeamSkillResponse response = service.uploadSkill(
                USER_ID, TEAM_ID, new MockMultipartFile("file", "lint.tar.gz", "application/gzip", archive), null);

        assertThat(response.scope()).isEqualTo(SkillScope.AGENT);
    }

    @Test
    void uploadRejectsMissingDescription() throws Exception {
        MockMultipartFile file =
                new MockMultipartFile("file", "lint.tar.gz", "application/gzip", rawSkillArchive(null, "name: lint\n"));

        assertThatThrownBy(() -> service.uploadSkill(USER_ID, TEAM_ID, file, SkillScope.AGENT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requires a description");
        verify(blobStorageService, never()).putObject(any(), any(byte[].class), any());
    }

    @Test
    void uploadRejectsNameThatDoesNotMatchWrapperDirectory() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file",
                "lint.tar.gz",
                "application/gzip",
                rawSkillArchive("wrapper", "name: lint\ndescription: Lint\n"));

        assertThatThrownBy(() -> service.uploadSkill(USER_ID, TEAM_ID, file, SkillScope.AGENT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must match its location 'wrapper'");
        verify(blobStorageService, never()).putObject(any(), any(byte[].class), any());
    }

    @Test
    void writeSkillFromSandboxCreatesNewSkill() throws Exception {
        byte[] archive = rawSkillArchive("lint", "name: lint\ndescription: Run lint\n");
        when(teamSkillRepository.findByTeamIdAndName(TEAM_ID, "lint")).thenReturn(Optional.empty());
        when(teamRepository.findById(TEAM_ID)).thenReturn(Optional.of(team()));
        when(teamSkillRepository.saveAndFlush(any(TeamSkill.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        TeamSkillWriteResult result = service.writeSkillFromSandbox(TEAM_ID, archive);

        assertThat(result.status()).isEqualTo(TeamSkillWriteResult.Status.CREATED);
        assertThat(result.name()).isEqualTo("lint");
        assertThat(result.checksumSha256()).matches("[a-f0-9]{64}");

        ArgumentCaptor<byte[]> content = ArgumentCaptor.forClass(byte[].class);
        verify(blobStorageService)
                .putObject(eq("skills/teams/" + TEAM_ID + "/lint.tar.gz"), content.capture(), eq("application/gzip"));
        assertThat(result.checksumSha256()).isEqualTo(archiveService.sha256(content.getValue()));

        ArgumentCaptor<TeamSkill> saved = ArgumentCaptor.forClass(TeamSkill.class);
        verify(teamSkillRepository).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getDescription()).isEqualTo("Run lint");
        assertThat(saved.getValue().isEnabled()).isTrue();
        assertThat(saved.getValue().getScope()).isEqualTo(SkillScope.AGENT);
        assertThat(saved.getValue().getBlobPath()).isEqualTo("skills/teams/" + TEAM_ID + "/lint.tar.gz");
        verify(eventPublisher).publishEvent(new TeamEntityChangedEvent(TEAM_ID, TeamEntityType.SKILLS));
    }

    @Test
    void writeSkillFromSandboxUpdatesExistingSkillInPlace() throws Exception {
        TeamSkill existing = skill(TEAM_ID, "lint");
        existing.setDescription("Old description");
        existing.setEnabled(false);
        existing.setScope(SkillScope.PLANNING);
        byte[] archive = rawSkillArchive("lint", "name: lint\ndescription: New description\n");
        when(teamSkillRepository.findByTeamIdAndName(TEAM_ID, "lint")).thenReturn(Optional.of(existing));
        when(teamRepository.findById(TEAM_ID)).thenReturn(Optional.of(team()));
        when(teamSkillRepository.saveAndFlush(any(TeamSkill.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        TeamSkillWriteResult result = service.writeSkillFromSandbox(TEAM_ID, archive);

        assertThat(result.status()).isEqualTo(TeamSkillWriteResult.Status.UPDATED);
        assertThat(result.name()).isEqualTo("lint");
        ArgumentCaptor<TeamSkill> saved = ArgumentCaptor.forClass(TeamSkill.class);
        verify(teamSkillRepository).saveAndFlush(saved.capture());
        assertThat(saved.getValue()).isSameAs(existing);
        assertThat(saved.getValue().getDescription()).isEqualTo("New description");
        assertThat(saved.getValue().isEnabled())
                .as("Sandbox write must not flip the enabled flag of an existing skill")
                .isFalse();
        assertThat(saved.getValue().getScope())
                .as("Sandbox write must preserve the scope of an existing skill")
                .isEqualTo(SkillScope.PLANNING);
        assertThat(saved.getValue().getChecksumSha256()).isEqualTo(result.checksumSha256());
        verify(eventPublisher).publishEvent(new TeamEntityChangedEvent(TEAM_ID, TeamEntityType.SKILLS));
    }

    @Test
    void writeSkillFromSandboxRejectsDescriptionOverLimit() throws Exception {
        String longDescription = "d".repeat(256);
        byte[] archive = rawSkillArchive("lint", "name: lint\ndescription: " + longDescription + "\n");

        assertThatThrownBy(() -> service.writeSkillFromSandbox(TEAM_ID, archive))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("255");
        verify(teamSkillRepository, never()).saveAndFlush(any());
        verify(blobStorageService, never()).putObject(any(), any(byte[].class), any());
    }

    @Test
    void writeSkillFromSandboxAcceptsDescriptionAtLimit() throws Exception {
        String maxDescription = "d".repeat(255);
        byte[] archive = rawSkillArchive("lint", "name: lint\ndescription: " + maxDescription + "\n");
        when(teamSkillRepository.findByTeamIdAndName(TEAM_ID, "lint")).thenReturn(Optional.empty());
        when(teamRepository.findById(TEAM_ID)).thenReturn(Optional.of(team()));
        when(teamSkillRepository.saveAndFlush(any(TeamSkill.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        TeamSkillWriteResult result = service.writeSkillFromSandbox(TEAM_ID, archive);

        assertThat(result.status()).isEqualTo(TeamSkillWriteResult.Status.CREATED);
    }

    @Test
    void writeSkillFromSandboxUniqueConstraintViolationDoesNotTouchBlob() throws Exception {
        byte[] archive = rawSkillArchive("lint", "name: lint\ndescription: Run lint\n");
        when(teamSkillRepository.findByTeamIdAndName(TEAM_ID, "lint")).thenReturn(Optional.empty());
        when(teamRepository.findById(TEAM_ID)).thenReturn(Optional.of(team()));
        when(teamSkillRepository.saveAndFlush(any(TeamSkill.class)))
                .thenThrow(new DataIntegrityViolationException(
                        "duplicate", new java.sql.SQLException("duplicate key value", "23505")));

        assertThatThrownBy(() -> service.writeSkillFromSandbox(TEAM_ID, archive))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Team skill already exists");
        verify(blobStorageService, never()).putObject(any(), any(byte[].class), any());
    }

    @Test
    void writeSkillFromSandboxNonUniqueIntegrityViolationIsNotReportedAsAlreadyExists() throws Exception {
        byte[] archive = rawSkillArchive("lint", "name: lint\ndescription: Run lint\n");
        when(teamSkillRepository.findByTeamIdAndName(TEAM_ID, "lint")).thenReturn(Optional.empty());
        when(teamRepository.findById(TEAM_ID)).thenReturn(Optional.of(team()));
        when(teamSkillRepository.saveAndFlush(any(TeamSkill.class)))
                .thenThrow(new DataIntegrityViolationException(
                        "value too long", new java.sql.SQLException("value too long", "22001")));

        assertThatThrownBy(() -> service.writeSkillFromSandbox(TEAM_ID, archive))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Unable to save team skill");
        verify(blobStorageService, never()).putObject(any(), any(byte[].class), any());
    }

    @Test
    void writeSkillFromSandboxRejectsArchiveWithoutDescription() throws Exception {
        byte[] archive = rawSkillArchive("lint", "name: lint\n");

        assertThatThrownBy(() -> service.writeSkillFromSandbox(TEAM_ID, archive))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requires a description");
        verify(blobStorageService, never()).putObject(any(), any(byte[].class), any());
        verify(teamSkillRepository, never()).saveAndFlush(any());
    }

    @Test
    void deleteRemovesArchiveAndRecord() {
        TeamSkill skill = skill(TEAM_ID, "lint");
        when(teamSkillRepository.findByTeamIdAndId(TEAM_ID, skill.getId())).thenReturn(Optional.of(skill));

        service.deleteSkill(USER_ID, TEAM_ID, skill.getId());

        verify(blobStorageService).deleteObject(skill.getBlobPath());
        verify(teamSkillRepository).delete(skill);
        verify(eventPublisher).publishEvent(new TeamEntityChangedEvent(TEAM_ID, TeamEntityType.SKILLS));
    }

    @Test
    void tenantIsolationCannotAccessAnotherTeamsSkill() {
        when(teamSkillRepository.findByTeamIdAndId(eq(TEAM_ID), any())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.getSkill(USER_ID, TEAM_ID, UUID.randomUUID()))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(
                                ((ResponseStatusException) e).getStatusCode().value())
                        .isEqualTo(404));
    }

    private Team team() {
        Team team = new Team();
        team.setId(TEAM_ID);
        return team;
    }

    private static TeamSkill skill(UUID teamId, String name) {
        TeamSkill skill = new TeamSkill();
        skill.setId(UUID.randomUUID());
        skill.setTeam(new Team());
        skill.setName(name);
        skill.setDescription("Run lint");
        skill.setBlobPath("skills/teams/" + teamId + "/" + name + ".tar.gz");
        skill.setChecksumSha256("a".repeat(64));
        skill.setEnabled(true);
        skill.setCreatedAt(Instant.now());
        skill.setUpdatedAt(Instant.now());
        return skill;
    }

    private byte[] skillArchive(String name, String description) throws Exception {
        Path skillRoot = Files.createDirectories(directory.resolve("source-" + name));
        Files.writeString(skillRoot.resolve("SKILL.md"), """
                ---
                name: %s
                description: %s
                ---
                """.formatted(name, description));
        return archiveService.createArchive(skillRoot);
    }

    private byte[] rawSkillArchive(String wrapper, String frontmatterBody) throws Exception {
        Path source = Files.createDirectories(directory.resolve("raw-" + System.nanoTime()));
        Path skillRoot = wrapper == null ? source : Files.createDirectories(source.resolve(wrapper));
        Files.writeString(skillRoot.resolve("SKILL.md"), "---\n" + frontmatterBody + "---\n");
        return archiveService.createArchive(source);
    }

    private static byte[] maliciousArchive(String entryName) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GzipCompressorOutputStream gzip = new GzipCompressorOutputStream(bytes);
                TarArchiveOutputStream tar = new TarArchiveOutputStream(gzip)) {
            byte[] payload = "root".getBytes(StandardCharsets.UTF_8);
            TarArchiveEntry entry = new TarArchiveEntry(entryName);
            entry.setSize(payload.length);
            tar.putArchiveEntry(entry);
            tar.write(payload);
            tar.closeArchiveEntry();
        }
        return bytes.toByteArray();
    }
}
