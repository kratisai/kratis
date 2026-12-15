package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.kratisai.controlplane.model.CredentialType;
import com.kratisai.controlplane.model.RepoCredential;
import com.kratisai.controlplane.model.Repository;
import com.kratisai.controlplane.model.RepositoryType;
import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.repository.RepositoryRepository;
import com.kratisai.controlplane.testsupport.DatabaseCleaner;
import com.kratisai.controlplane.testsupport.FakeGitHubApiClientConfig.FakeGitHubApiClient;
import com.kratisai.controlplane.testsupport.SpringIntegrationTest;
import com.kratisai.controlplane.testsupport.TestDataFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringIntegrationTest
class RemoteFileReaderServiceIntegrationTest {

    @Autowired
    private RemoteFileReaderService remoteFileReaderService;

    @Autowired
    private BatchResolutionService batchResolutionService;

    @Autowired
    private TestDataFactory testDataFactory;

    @Autowired
    private DatabaseCleaner databaseCleaner;

    @Autowired
    private RepositoryRepository repositoryRepository;

    @Autowired
    private FakeGitHubApiClient fakeGitHubApiClient;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private Team team;

    @BeforeEach
    void setUp() {
        fakeGitHubApiClient.reset();
        databaseCleaner.cleanAll();
        team = testDataFactory.createUserAndTeam().team();
    }

    @AfterEach
    void tearDown() {
        fakeGitHubApiClient.reset();
        databaseCleaner.cleanAll();
    }

    @Test
    void readFile_withDetachedRepositoryAndInitializedCredential_returnsFileContent() {
        RepoCredential credential = testDataFactory.createCredential(team, "PAT", CredentialType.PAT, "pat-secret");
        Repository repository = saveGitHubRepository("kratisai/kratis", credential);

        String content = remoteFileReaderService.readFile(repository, "src/Main.java", "main");

        assertThat(content).isEqualTo("mock file content");
    }

    @Test
    void readFile_withShortName_resolvesThroughBatchResolutionService() {
        RepoCredential credential = testDataFactory.createCredential(team, "PAT", CredentialType.PAT, "pat-secret");
        saveGitHubRepository("kratisai/kratis", credential);

        // Mirrors the production call path: resolution and read share the caller's transaction, so
        // the lazy credential proxy stays attached.
        String content = new TransactionTemplate(transactionManager).execute(status -> {
            Repository resolved = batchResolutionService.resolveRepository(team.getId(), "kratis");
            return remoteFileReaderService.readFile(resolved, "src/Main.java", "main");
        });

        assertThat(content).isEqualTo("mock file content");
    }

    @Test
    void readFile_providerFailure_propagatesException() {
        RepoCredential credential = testDataFactory.createCredential(team, "PAT", CredentialType.PAT, "pat-secret");
        Repository repository = saveGitHubRepository("kratis", credential);

        fakeGitHubApiClient.setShouldThrow(true);

        assertThatThrownBy(() -> remoteFileReaderService.readFile(repository, "src/Main.java", "main"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Simulated GitHub API failure");
    }

    @Test
    void readFile_withPathTraversal_throwsBeforeResolvingCredential() {
        RepoCredential credential = testDataFactory.createCredential(team, "PAT", CredentialType.PAT, "pat-secret");
        Repository repository = saveGitHubRepository("kratis", credential);

        assertThatThrownBy(() -> remoteFileReaderService.readFile(repository, "../etc/passwd", "main"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Path traversal is not allowed.");
    }

    @Test
    void resolveRepository_unknownName_throws() {
        assertThatThrownBy(() -> batchResolutionService.resolveRepository(team.getId(), "missing"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not found");
    }

    private Repository saveGitHubRepository(String name, RepoCredential credential) {
        Repository repository =
                new Repository(name, "https://github.com/kratisai/kratis.git", "main", RepositoryType.GITHUB);
        repository.setTeam(team);
        repository.setCredential(credential);
        return repositoryRepository.save(repository);
    }
}
