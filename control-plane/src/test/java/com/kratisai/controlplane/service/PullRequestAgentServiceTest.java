package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload;
import com.kratisai.controlplane.api.wsdto.RpcErrorException;
import com.kratisai.controlplane.git.credential.GitAuthMaterial;
import com.kratisai.controlplane.git.provider.PullRequestActivityItem;
import com.kratisai.controlplane.git.provider.PullRequestSnapshot;
import com.kratisai.controlplane.git.provider.RepoProvider;
import com.kratisai.controlplane.git.provider.RepoProviderRegistry;
import com.kratisai.controlplane.model.ChangeSet;
import com.kratisai.controlplane.model.Repository;
import com.kratisai.controlplane.model.RepositoryType;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class PullRequestAgentServiceTest {

    private final RepoProviderRegistry providerRegistry = mock(RepoProviderRegistry.class);
    private final GitCredentialResolver credentialResolver = mock(GitCredentialResolver.class);
    private final SandboxExecutionRepository executionRepository = mock(SandboxExecutionRepository.class);
    private final JwtService jwtService = mock(JwtService.class);
    private final RepoProvider provider = mock(RepoProvider.class);
    private final Repository repository =
            new Repository("repo", "https://github.com/acme/repo.git", "main", RepositoryType.GITHUB);
    private final GitAuthMaterial auth = GitAuthMaterial.ofToken("tok");

    private PullRequestAgentService service;
    private SandboxExecution execution;

    @BeforeEach
    void setUp() {
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        service = new PullRequestAgentService(
                providerRegistry, credentialResolver, executionRepository, jwtService, transactionManager);
        execution = new SandboxExecution();
        execution.setId(java.util.UUID.randomUUID());
        execution.setRepository(repository);
        when(executionRepository.findWithPullRequestGraphById(execution.getId()))
                .thenReturn(Optional.of(execution));
        when(providerRegistry.getProvider(repository)).thenReturn(provider);
        when(provider.supportsPullRequests()).thenReturn(true);
        when(credentialResolver.resolve(repository)).thenReturn(auth);
        when(provider.getPullRequest(repository, auth, 42L))
                .thenReturn(new PullRequestSnapshot(
                        42L,
                        PullRequestSnapshot.PullRequestState.OPEN,
                        "https://github.com/acme/repo/pull/42",
                        "feat",
                        "main",
                        "headsha",
                        null));
    }

    @Test
    void listActivityFiltersResolvedThreadsAndSortsByUpdatedDesc() {
        PullRequestActivityItem resolved = activityItem(
                "thread:t2", "a", PullRequestActivityItem.State.RESOLVED, Instant.parse("2024-01-03T00:00:00Z"));
        PullRequestActivityItem open = activityItem("thread:t1", "a", null, Instant.parse("2024-01-02T00:00:00Z"));
        PullRequestActivityItem check = activityItem(
                "check:9", "ci", PullRequestActivityItem.State.FAILURE, Instant.parse("2024-01-01T00:00:00Z"));
        when(provider.listPullRequestActivity(repository, auth, 42L, "headsha", false))
                .thenReturn(List.of(check, resolved, open));

        EnvironmentResponsePayload.PrActivityResult result =
                service.listActivity(execution.getId(), 42L, null, null, true, false, false);

        assertThat(result.items())
                .extracting(EnvironmentResponsePayload.PrActivityItem::id)
                .containsExactly("thread:t1", "check:9");
        assertThat(result.items()).allSatisfy(item -> assertThat(item.body()).isNull());
        assertThat(result.checksState()).isEqualTo(EnvironmentResponsePayload.ChecksOverallState.FAILED);
        assertThat(result.totalItems()).isEqualTo(2);
        assertThat(result.nextCursor()).isNull();
        assertThat(result.prNumber()).isEqualTo(42L);
    }

    @Test
    void listActivityPaginatesWithOpaqueCursor() {
        List<PullRequestActivityItem> items = new java.util.ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            items.add(activityItem("comment:" + i, "a", null, Instant.parse("2024-01-0" + i + "T00:00:00Z")));
        }
        when(provider.listPullRequestActivity(repository, auth, 42L, "headsha", false))
                .thenReturn(items);

        EnvironmentResponsePayload.PrActivityResult first =
                service.listActivity(execution.getId(), 42L, null, 2, false, false, false);

        assertThat(first.items())
                .extracting(EnvironmentResponsePayload.PrActivityItem::id)
                .containsExactly("comment:5", "comment:4");
        assertThat(first.nextCursor()).isNotNull();
        assertThat(first.totalItems()).isEqualTo(5);

        EnvironmentResponsePayload.PrActivityResult second =
                service.listActivity(execution.getId(), 42L, first.nextCursor(), 2, false, false, false);

        assertThat(second.items())
                .extracting(EnvironmentResponsePayload.PrActivityItem::id)
                .containsExactly("comment:3", "comment:2");

        EnvironmentResponsePayload.PrActivityResult third =
                service.listActivity(execution.getId(), 42L, second.nextCursor(), 2, false, false, false);
        assertThat(third.items())
                .extracting(EnvironmentResponsePayload.PrActivityItem::id)
                .containsExactly("comment:1");
        assertThat(third.nextCursor()).isNull();
    }

    @Test
    void listActivityFailedOnlyFiltersBeforePagination() {
        PullRequestActivityItem failed = activityItem(
                "check:1", "ci", PullRequestActivityItem.State.FAILURE, Instant.parse("2024-01-01T00:00:00Z"));
        PullRequestActivityItem passed = activityItem(
                "check:2", "ci", PullRequestActivityItem.State.SUCCESS, Instant.parse("2024-01-02T00:00:00Z"));
        PullRequestActivityItem comment = activityItem("comment:3", "a", null, Instant.parse("2024-01-03T00:00:00Z"));
        when(provider.listPullRequestActivity(repository, auth, 42L, "headsha", false))
                .thenReturn(List.of(failed, passed, comment));

        EnvironmentResponsePayload.PrActivityResult result =
                service.listActivity(execution.getId(), 42L, null, 1, false, false, true);

        assertThat(result.items())
                .extracting(EnvironmentResponsePayload.PrActivityItem::id)
                .containsExactly("check:1");
        assertThat(result.totalItems()).isEqualTo(1);
        assertThat(result.nextCursor()).isNull();
    }

    @Test
    void listActivityRejectsNonPositiveLimit() {
        when(provider.listPullRequestActivity(repository, auth, 42L, "headsha", false))
                .thenReturn(List.of());

        assertThatThrownBy(() -> service.listActivity(execution.getId(), 42L, null, 0, false, false, false))
                .isInstanceOf(RpcErrorException.class);
        assertThatThrownBy(() -> service.listActivity(execution.getId(), 42L, null, -1, false, false, false))
                .isInstanceOf(RpcErrorException.class);
    }

    @Test
    void listActivityClampsLimitToMaximumPageSize() {
        List<PullRequestActivityItem> items = new java.util.ArrayList<>();
        for (int i = 1; i <= 150; i++) {
            items.add(activityItem(
                    "comment:" + i,
                    "a",
                    null,
                    Instant.parse("2024-01-01T00:00:00Z").plusSeconds(i)));
        }
        when(provider.listPullRequestActivity(repository, auth, 42L, "headsha", false))
                .thenReturn(items);

        EnvironmentResponsePayload.PrActivityResult result =
                service.listActivity(execution.getId(), 42L, null, 500, false, false, false);

        assertThat(result.items()).hasSize(PullRequestAgentService.MAX_PAGE_SIZE);
        assertThat(result.nextCursor()).isNotNull();
    }

    @Test
    void listActivityRejectsInvalidCursor() {
        when(provider.listPullRequestActivity(repository, auth, 42L, "headsha", false))
                .thenReturn(List.of());

        assertThatThrownBy(() -> service.listActivity(execution.getId(), 42L, "!!!", null, false, false, false))
                .isInstanceOf(RpcErrorException.class);
    }

    @Test
    void listActivityExcludesOutdatedItemsUnlessRequested() {
        PullRequestActivityItem outdated = new PullRequestActivityItem(
                "thread:outdated",
                "a",
                Instant.parse("2024-01-02T00:00:00Z"),
                Instant.parse("2024-01-02T00:00:00Z"),
                null,
                null,
                null,
                "a.java",
                3,
                true,
                new PullRequestActivityItem.ReplyTarget("outdated", "outdated", false),
                0,
                4,
                "old",
                "old",
                List.of(),
                List.of());
        when(provider.listPullRequestActivity(repository, auth, 42L, "headsha", false))
                .thenReturn(List.of(outdated));

        assertThat(service.listActivity(execution.getId(), 42L, null, null, false, false, false)
                        .items())
                .isEmpty();
        assertThat(service.listActivity(execution.getId(), 42L, null, null, false, true, false)
                        .items())
                .hasSize(1);
    }

    @Test
    void getActivityItemReturnsFullBodyAndReplies() {
        PullRequestActivityItem item = new PullRequestActivityItem(
                "thread:1",
                "a",
                Instant.parse("2024-01-02T00:00:00Z"),
                Instant.parse("2024-01-01T00:00:00Z"),
                null,
                null,
                "https://example.test/pr/42#discussion_r1",
                "a.java",
                7,
                false,
                new PullRequestActivityItem.ReplyTarget(null, "1", false),
                1,
                100,
                "x".repeat(600),
                "x".repeat(100),
                List.of(new PullRequestActivityItem.Reply("b", Instant.parse("2024-01-03T00:00:00Z"), "reply body")),
                List.of());
        when(provider.getPullRequestActivityItem(repository, auth, 42L, "headsha", "thread:1"))
                .thenReturn(item);

        EnvironmentResponsePayload.PrActivityItemResult result =
                service.getActivityItem(execution.getId(), 42L, "thread:1", false);

        assertThat(result.item().body()).hasSize(100);
        assertThat(result.item().replies()).hasSize(1);
        assertThat(result.item().replyCommentId()).isEqualTo("1");
        assertThat(result.item().url()).isEqualTo("https://example.test/pr/42#discussion_r1");
    }

    private static PullRequestActivityItem activityItem(
            String id, String author, PullRequestActivityItem.State state, Instant updatedAt) {
        return new PullRequestActivityItem(
                id, author, updatedAt, updatedAt, state, null, null, null, null, false, null, 0, 4, "body", "body",
                List.of(), List.of());
    }

    @Test
    void unsupportedProviderFailsClearly() {
        when(provider.supportsPullRequests()).thenReturn(false);

        assertThatThrownBy(() -> service.listActivity(execution.getId(), 42L, null, null, false, false, false))
                .isInstanceOf(RpcErrorException.class);
    }

    @Test
    void fallsBackToPublishedBranchNeverTargetBranchWhenNoPrChangeSetExists() {
        execution.setTargetBranch("main");
        ChangeSet branchPush =
                new ChangeSet(execution, 1, "base", "head", "feat/direct-push", null, null, null, Instant.now());
        execution.addChangeSet(branchPush);

        when(provider.findOpenPullRequestForHead(repository, auth, "feat/direct-push"))
                .thenReturn(Optional.of(new PullRequestSnapshot(
                        99L,
                        PullRequestSnapshot.PullRequestState.OPEN,
                        "https://github.com/acme/repo/pull/99",
                        "feat/direct-push",
                        "main",
                        "headsha",
                        null)));
        when(provider.listPullRequestActivity(repository, auth, 99L, "headsha", false))
                .thenReturn(List.of());

        EnvironmentResponsePayload.PrActivityResult result =
                service.listActivity(execution.getId(), null, null, null, false, false, false);
        assertThat(result.prNumber()).isEqualTo(99L);
    }
}
