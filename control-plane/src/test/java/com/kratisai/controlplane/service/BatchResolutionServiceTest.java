package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.model.IngestionBatch;
import com.kratisai.controlplane.model.IngestionStatus;
import com.kratisai.controlplane.model.Repository;
import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.repository.IngestionBatchRepository;
import com.kratisai.controlplane.repository.RepositoryRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class BatchResolutionServiceTest {

    @Mock
    private RepositoryRepository repositoryRepository;

    @Mock
    private IngestionBatchRepository batchRepository;

    private BatchResolutionService batchResolutionService;

    private UUID teamId;
    private Repository testRepo;
    private IngestionBatch activeBatch;

    @BeforeEach
    void setUp() {
        batchResolutionService = new BatchResolutionService(repositoryRepository, batchRepository);

        teamId = UUID.randomUUID();
        Team team = new Team();
        team.setId(teamId);

        testRepo = new Repository();
        testRepo.setId(UUID.randomUUID());
        testRepo.setName("test-repo");
        testRepo.setTeam(team);

        activeBatch = new IngestionBatch();
        activeBatch.setId(UUID.randomUUID());
        activeBatch.setStatus(IngestionStatus.SUCCESS);
        activeBatch.setActive(true);
    }

    @Test
    void resolveActiveBatch_withValidRepo_returnsBatch() {
        when(repositoryRepository.findByTeamId(teamId)).thenReturn(List.of(testRepo));
        when(batchRepository.findByRepositoryIdAndIsActiveTrue(testRepo.getId()))
                .thenReturn(Optional.of(activeBatch));

        IngestionBatch result = batchResolutionService.resolveActiveBatch(teamId, "test-repo");

        assertThat(result).isEqualTo(activeBatch);
    }

    @Test
    void resolveActiveBatch_withNullRepoName_throwsException() {
        assertThatThrownBy(() -> batchResolutionService.resolveActiveBatch(teamId, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Repository name must not be blank");
    }

    @Test
    void resolveActiveBatch_withBlankRepoName_throwsException() {
        assertThatThrownBy(() -> batchResolutionService.resolveActiveBatch(teamId, "  "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Repository name must not be blank");
    }

    @Test
    void resolveActiveBatch_withNonexistentRepo_throwsException() {
        when(repositoryRepository.findByTeamId(teamId)).thenReturn(List.of(testRepo));

        assertThatThrownBy(() -> batchResolutionService.resolveActiveBatch(teamId, "nonexistent"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not found for team");
    }

    @Test
    void resolveActiveBatch_withNoActiveBatch_throwsException() {
        when(repositoryRepository.findByTeamId(teamId)).thenReturn(List.of(testRepo));
        when(batchRepository.findByRepositoryIdAndIsActiveTrue(testRepo.getId()))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> batchResolutionService.resolveActiveBatch(teamId, "test-repo"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("No active ingestion batch");
    }

    @Test
    void resolveRepository_withValidRepo_returnsRepository() {
        when(repositoryRepository.findByTeamId(teamId)).thenReturn(List.of(testRepo));

        Repository result = batchResolutionService.resolveRepository(teamId, "test-repo");

        assertThat(result).isEqualTo(testRepo);
    }

    @Test
    void resolveRepository_withNullRepoName_throwsException() {
        assertThatThrownBy(() -> batchResolutionService.resolveRepository(teamId, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Repository name must not be blank");
    }

    @Test
    void resolveRepository_withBlankRepoName_throwsException() {
        assertThatThrownBy(() -> batchResolutionService.resolveRepository(teamId, ""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Repository name must not be blank");
    }

    @Test
    void resolveRepository_withNonexistentRepo_throwsException() {
        when(repositoryRepository.findByTeamId(teamId)).thenReturn(List.of(testRepo));

        assertThatThrownBy(() -> batchResolutionService.resolveRepository(teamId, "nonexistent"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not found for team");
    }

    @Test
    void resolveRepository_returnsOwnerRepoMatch_whenShortNameGiven() {
        Repository ownerRepo = repository("kratisai/kratis-ai");
        when(repositoryRepository.findByTeamId(teamId)).thenReturn(List.of(ownerRepo));

        Repository result = batchResolutionService.resolveRepository(teamId, "kratis-ai");

        assertThat(result).isEqualTo(ownerRepo);
    }

    @Test
    void resolveRepository_returnsExactName_whenStoredNameMatchesCaller() {
        Repository repo = repository("kratisai/kratis-ai");
        when(repositoryRepository.findByTeamId(teamId)).thenReturn(List.of(repo));

        assertThat(batchResolutionService.resolveRepository(teamId, "kratisai/kratis-ai"))
                .isEqualTo(repo);
    }

    @Test
    void resolveRepository_returnsMatch_whenCallerNameDiffersInCase() {
        Repository repo = repository("kratisai/kratis-ai");
        when(repositoryRepository.findByTeamId(teamId)).thenReturn(List.of(repo));

        assertThat(batchResolutionService.resolveRepository(teamId, "KRATISAI/KRATIS-AI"))
                .isEqualTo(repo);
    }

    @Test
    void resolveRepository_returnsMatch_whenStoredNameIsShortAndCallerPassesOwnerForm() {
        Repository repo = repository("kratis-ai");
        when(repositoryRepository.findByTeamId(teamId)).thenReturn(List.of(repo));

        assertThat(batchResolutionService.resolveRepository(teamId, "kratisai/kratis-ai"))
                .isEqualTo(repo);
    }

    @Test
    void resolveRepository_returnsMatch_whenCallerUsesPunctuationVariants() {
        Repository repo = repository("kratisai/kratis-ai");
        when(repositoryRepository.findByTeamId(teamId)).thenReturn(List.of(repo));

        assertThat(batchResolutionService.resolveRepository(teamId, "kratis_ai"))
                .isEqualTo(repo);
        assertThat(batchResolutionService.resolveRepository(teamId, "kratis.ai"))
                .isEqualTo(repo);
        assertThat(batchResolutionService.resolveRepository(teamId, "kratis ai"))
                .isEqualTo(repo);
    }

    @Test
    void resolveRepository_returnsMatch_whenCallerPassesPartialName() {
        Repository repo = repository("kratisai/kratis-auth-service");
        when(repositoryRepository.findByTeamId(teamId)).thenReturn(List.of(repo));

        assertThat(batchResolutionService.resolveRepository(teamId, "auth")).isEqualTo(repo);
    }

    @Test
    void resolveRepository_prefersExactMatch_overContainmentSibling() {
        Repository exact = repository("foo-bar");
        Repository nested = repository("foo");
        when(repositoryRepository.findByTeamId(teamId)).thenReturn(List.of(nested, exact));

        assertThat(batchResolutionService.resolveRepository(teamId, "foo-bar")).isEqualTo(exact);
    }

    @Test
    void resolveRepository_prefersExactMatch_whenCallerUsesExactOwnerRepoForm() {
        Repository exact = repository("kratisai/kratis-ai");
        Repository nested = repository("kratisai");
        when(repositoryRepository.findByTeamId(teamId)).thenReturn(List.of(nested, exact));

        assertThat(batchResolutionService.resolveRepository(teamId, "kratisai/kratis-ai"))
                .isEqualTo(exact);
    }

    @Test
    void resolveRepository_ignoresStoredNameThatNormalizesToNothing() {
        Repository separatorOnly = repository("-");
        when(repositoryRepository.findByTeamId(teamId)).thenReturn(List.of(separatorOnly));

        assertThatThrownBy(() -> batchResolutionService.resolveRepository(teamId, "anything"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not found for team");
    }

    @Test
    void resolveRepository_throwsAmbiguous_whenPunctuationVariantsCollide() {
        Repository first = repository("a/foo.bar");
        Repository second = repository("b/foo_bar");
        when(repositoryRepository.findByTeamId(teamId)).thenReturn(List.of(first, second));

        assertThatThrownBy(() -> batchResolutionService.resolveRepository(teamId, "foo bar"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Repository 'foo bar' is ambiguous for team " + teamId
                        + "; matching repositories: [a/foo.bar, b/foo_bar]");
    }

    @Test
    void resolveRepository_throwsAmbiguous_whenShortNamesCollide() {
        Repository first = repository("a/foo");
        Repository second = repository("b/foo");
        when(repositoryRepository.findByTeamId(teamId)).thenReturn(List.of(first, second));

        assertThatThrownBy(() -> batchResolutionService.resolveRepository(teamId, "foo"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(
                        "Repository 'foo' is ambiguous for team " + teamId + "; matching repositories: [a/foo, b/foo]");
    }

    @Test
    void resolveRepository_throwsAmbiguous_whenOnlyCaseFoldingCollides() {
        Repository first = repository("Foo");
        Repository second = repository("foo");
        when(repositoryRepository.findByTeamId(teamId)).thenReturn(List.of(first, second));

        assertThatThrownBy(() -> batchResolutionService.resolveRepository(teamId, "foo"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Repository 'foo' is ambiguous for team " + teamId + "; matching repositories: [Foo, foo]");
    }

    @Test
    void resolveRepository_throwsAmbiguous_whenOwnerPrefixMatchesSeveralRepositories() {
        Repository first = repository("kratisai/kratis-ai");
        Repository second = repository("kratisai/kratis-web");
        when(repositoryRepository.findByTeamId(teamId)).thenReturn(List.of(first, second));

        assertThatThrownBy(() -> batchResolutionService.resolveRepository(teamId, "kratisai"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Repository 'kratisai' is ambiguous for team " + teamId
                        + "; matching repositories: [kratisai/kratis-ai, kratisai/kratis-web]");
    }

    @Test
    void resolveRepository_throwsNotFound_whenNoRepositoryMatches() {
        when(repositoryRepository.findByTeamId(teamId)).thenReturn(List.of(repository("kratisai/kratis-ai")));

        assertThatThrownBy(() -> batchResolutionService.resolveRepository(teamId, "other-repo"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Repository 'other-repo' not found for team " + teamId);
    }

    @Test
    void resolveRepository_throwsNotFound_whenCallerNameNormalizesToNothing() {
        assertThatThrownBy(() -> batchResolutionService.resolveRepository(teamId, "/"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Repository '/' not found for team " + teamId);
        assertThatThrownBy(() -> batchResolutionService.resolveRepository(teamId, "-"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Repository '-' not found for team " + teamId);
        verifyNoInteractions(repositoryRepository);
    }

    private Repository repository(String name) {
        Repository repo = new Repository();
        repo.setId(UUID.randomUUID());
        repo.setName(name);
        return repo;
    }
}
