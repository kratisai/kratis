package com.kratisai.controlplane.git.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.api.restdto.PullRequestResultDto;
import com.kratisai.controlplane.api.restdto.RemoteRepositoryDto;
import com.kratisai.controlplane.git.credential.GitAuthMaterial;
import com.kratisai.controlplane.model.RepoCredential;
import com.kratisai.controlplane.model.Repository;
import com.kratisai.controlplane.model.RepositoryType;
import com.kratisai.controlplane.model.RepositoryVisibility;
import com.kratisai.controlplane.model.Team;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class GitLabRepoProviderTest {

    @Mock
    private GitLabApiService gitLabApiService;

    private GitLabRepoProvider provider;
    private Repository testRepo;

    @BeforeEach
    void setUp() {
        provider = new GitLabRepoProvider(gitLabApiService);
        testRepo = new Repository(
                "test-repo", "https://gitlab.com/group/subgroup/repo.git", "main", RepositoryType.GITLAB);
    }

    @Test
    void supportedType_returnsGitlab() {
        assertThat(provider.supportedType()).isEqualTo(RepositoryType.GITLAB);
    }

    @Test
    void readFile_delegatesToServiceWithProjectPathAndBaseUrl() {
        Team team = new Team("t", "d");
        RepoCredential credential = new RepoCredential(team, "gitlab-pat", null, null);
        credential.setProviderMetadata("{\"gitlabUrl\":\"https://gitlab.example.com\"}");
        testRepo.setCredential(credential);

        when(gitLabApiService.readFile(
                        eq("group/subgroup/repo"),
                        eq("src/App.java"),
                        eq("main"),
                        eq("tok"),
                        eq("https://gitlab.example.com")))
                .thenReturn("file content");

        String result = provider.readFile(testRepo, GitAuthMaterial.ofToken("tok"), "src/App.java", "main");

        assertThat(result).isEqualTo("file content");
    }

    @Test
    void readFile_withoutToken_throws() {
        assertThatThrownBy(() -> provider.readFile(testRepo, GitAuthMaterial.none(), "src/App.java", "main"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("token");
    }

    @Test
    void readFile_withInvalidUrl_throws() {
        testRepo.setUrl("invalid-url");

        assertThatThrownBy(() -> provider.readFile(testRepo, GitAuthMaterial.ofToken("tok"), "src/App.java", "main"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unable to extract");
    }

    @Test
    void listRepositories_usesGitLabUrlFromMetadata_whenPresent() {
        Team team = new Team("t", "d");
        RepoCredential credential = new RepoCredential(team, "gitlab-pat", null, null);
        credential.setProviderMetadata("{\"gitlabUrl\":\"https://gitlab.selfhosted.com\"}");
        RemoteRepositoryDto remote =
                new RemoteRepositoryDto("group/repo", "https://gitlab.selfhosted.com/group/repo.git", "", "main");
        when(gitLabApiService.listAvailableRepositories(eq("tok"), eq("https://gitlab.selfhosted.com")))
                .thenReturn(List.of(remote));

        List<RemoteRepositoryDto> result = provider.listRepositories(credential, GitAuthMaterial.ofToken("tok"));

        assertThat(result).containsExactly(remote);
    }

    @Test
    void listRepositories_defaultsToGitlabCom_whenNoMetadata() {
        Team team = new Team("t", "d");
        RepoCredential credential = new RepoCredential(team, "gitlab-pat", null, null);
        credential.setProviderMetadata("{}");
        RemoteRepositoryDto remote =
                new RemoteRepositoryDto("group/repo", "https://gitlab.com/group/repo.git", "", "main");
        when(gitLabApiService.listAvailableRepositories(eq("tok"), eq("https://gitlab.com")))
                .thenReturn(List.of(remote));

        List<RemoteRepositoryDto> result = provider.listRepositories(credential, GitAuthMaterial.ofToken("tok"));

        assertThat(result).containsExactly(remote);
    }

    @Test
    void listRepositories_withoutToken_throws() {
        Team team = new Team("t", "d");
        RepoCredential credential = new RepoCredential(team, "gitlab-pat", null, null);

        assertThatThrownBy(() -> provider.listRepositories(credential, GitAuthMaterial.none()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("token");
    }

    @Test
    void createPullRequest_withValidToken_delegatesToApiService() {
        CreatePullRequestCommand command =
                new CreatePullRequestCommand("feature/test", "main", "MR Title", "MR Description", true);
        PullRequestResultDto expected = new PullRequestResultDto(
                10, "https://gitlab.com/group/subgroup/repo/-/merge_requests/10", "feature/test", "main");

        when(gitLabApiService.createPullRequest(
                        eq("group/subgroup/repo"), eq(command), eq("tok"), eq("https://gitlab.com")))
                .thenReturn(expected);

        PullRequestResultDto result = provider.createPullRequest(testRepo, GitAuthMaterial.ofToken("tok"), command);

        assertThat(result).isEqualTo(expected);
        assertThat(provider.supportsPullRequests()).isTrue();
    }

    @Test
    void createPullRequest_withoutToken_throws() {
        CreatePullRequestCommand command =
                new CreatePullRequestCommand("feature/test", "main", "MR Title", "MR Description", false);

        assertThatThrownBy(() -> provider.createPullRequest(testRepo, GitAuthMaterial.none(), command))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("token");
    }

    @Test
    void createRepository_personalNamespace_createsUnderUsername() {
        RepoCredential credential = new RepoCredential(new Team("t", "d"), "pat", null, null);
        credential.setProviderMetadata("{\"provider\":\"gitlab\"}");
        CreateRepositoryCommand command =
                new CreateRepositoryCommand("fresh-repo", RepositoryVisibility.INTERNAL, "main");
        RemoteRepositoryDto remote = new RemoteRepositoryDto(
                "fake-user/fresh-repo", "https://gitlab.com/fake-user/fresh-repo.git", "", "main");

        when(gitLabApiService.getAuthenticatedUsername("tok", "https://gitlab.com"))
                .thenReturn("fake-user");
        when(gitLabApiService.findProject("fake-user/fresh-repo", "tok", "https://gitlab.com"))
                .thenReturn(Optional.empty());
        when(gitLabApiService.createRepository(null, command, "tok", "https://gitlab.com"))
                .thenReturn(remote);

        RemoteRepositoryDto result = provider.createRepository(credential, GitAuthMaterial.ofToken("tok"), command);

        assertThat(result).isEqualTo(remote);
    }

    @Test
    void createRepository_configuredGroup_createsUnderGroupNamespace() {
        RepoCredential credential = new RepoCredential(new Team("t", "d"), "pat", null, null);
        credential.setProviderMetadata("{\"provider\":\"gitlab\",\"gitlabGroup\":\"my-group\"}");
        CreateRepositoryCommand command =
                new CreateRepositoryCommand("fresh-repo", RepositoryVisibility.PRIVATE, "main");
        RemoteRepositoryDto remote = new RemoteRepositoryDto(
                "my-group/fresh-repo", "https://gitlab.com/my-group/fresh-repo.git", "", "main");

        when(gitLabApiService.getGroupId("my-group", "tok", "https://gitlab.com"))
                .thenReturn(77L);
        when(gitLabApiService.findProject("my-group/fresh-repo", "tok", "https://gitlab.com"))
                .thenReturn(Optional.empty());
        when(gitLabApiService.createRepository(77L, command, "tok", "https://gitlab.com"))
                .thenReturn(remote);

        RemoteRepositoryDto result = provider.createRepository(credential, GitAuthMaterial.ofToken("tok"), command);

        assertThat(result).isEqualTo(remote);
    }

    @Test
    void createRepository_existingNonEmpty_throws() {
        RepoCredential credential = new RepoCredential(new Team("t", "d"), "pat", null, null);
        credential.setProviderMetadata("{\"provider\":\"gitlab\"}");
        CreateRepositoryCommand command =
                new CreateRepositoryCommand("fresh-repo", RepositoryVisibility.PRIVATE, "main");
        RemoteRepositoryDto remote = new RemoteRepositoryDto(
                "fake-user/fresh-repo", "https://gitlab.com/fake-user/fresh-repo.git", "", "main");

        when(gitLabApiService.getAuthenticatedUsername("tok", "https://gitlab.com"))
                .thenReturn("fake-user");
        when(gitLabApiService.findProject("fake-user/fresh-repo", "tok", "https://gitlab.com"))
                .thenReturn(Optional.of(remote));
        when(gitLabApiService.projectHasCommits("fake-user/fresh-repo", "tok", "https://gitlab.com"))
                .thenReturn(true);

        assertThatThrownBy(() -> provider.createRepository(credential, GitAuthMaterial.ofToken("tok"), command))
                .isInstanceOf(RemoteRepositoryExistsException.class)
                .hasMessageContaining("already exists and is not empty");
    }

    @Test
    void listPullRequestActivity_delegatesToService() {
        PullRequestActivityItem item = sampleActivityItem();
        when(gitLabApiService.listPullRequestActivity(
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.eq(7L),
                        org.mockito.ArgumentMatchers.eq("sha"),
                        org.mockito.ArgumentMatchers.eq("tok"),
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.eq(false)))
                .thenReturn(List.of(item));

        assertThat(provider.listPullRequestActivity(testRepo, GitAuthMaterial.ofToken("tok"), 7L, "sha", false))
                .containsExactly(item);
    }

    @Test
    void getPullRequestActivityItem_delegatesToService() {
        PullRequestActivityItem item = sampleActivityItem();
        when(gitLabApiService.getPullRequestActivityItem(
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.eq(7L),
                        org.mockito.ArgumentMatchers.eq("sha"),
                        org.mockito.ArgumentMatchers.eq("tok"),
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.eq("check:1"),
                        org.mockito.ArgumentMatchers.eq(true)))
                .thenReturn(item);

        assertThat(provider.getPullRequestActivityItem(
                        testRepo, GitAuthMaterial.ofToken("tok"), 7L, "sha", "check:1", true))
                .isSameAs(item);
    }

    private static PullRequestActivityItem sampleActivityItem() {
        return new PullRequestActivityItem(
                "comment:1",
                "author",
                java.time.Instant.parse("2026-12-08T10:00:00Z"),
                java.time.Instant.parse("2026-12-08T09:00:00Z"),
                null,
                null,
                "https://example.invalid/pr/1#discussion",
                null,
                null,
                false,
                new PullRequestActivityItem.ReplyTarget(null, null, true),
                0,
                4,
                "body",
                "body",
                List.of(),
                null,
                List.of());
    }
}
