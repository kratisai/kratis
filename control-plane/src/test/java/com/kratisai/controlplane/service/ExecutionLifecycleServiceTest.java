package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.model.PrChecksState;
import com.kratisai.controlplane.model.PublishedPrStatus;
import com.kratisai.controlplane.model.SandboxExecutionStatus;
import com.kratisai.controlplane.repository.ChangeSetRepository;
import com.kratisai.controlplane.repository.SandboxExecutionActivityRepository;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ExecutionLifecycleServiceTest {

    private static final UUID ENV_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");

    @Mock
    private SandboxExecutionRepository sandboxExecutionRepository;

    @Mock
    private SandboxExecutionActivityRepository activityRepository;

    @Mock
    private ChangeSetRepository changeSetRepository;

    private ExecutionLifecycleService service;

    @BeforeEach
    void setUp() {
        service = new ExecutionLifecycleService(sandboxExecutionRepository, activityRepository, changeSetRepository);
    }

    @Test
    void hasPendingHitl_queriesAwaitingHumanHitlActivities() {
        when(activityRepository.existsPendingHitlForEnvironment(ENV_ID)).thenReturn(true);

        assertThat(service.hasPendingHitl(ENV_ID)).isTrue();
    }

    @Test
    void hasPendingHitl_falseForNullEnvironment() {
        assertThat(service.hasPendingHitl(null)).isFalse();
    }

    @Test
    void hasRunningExecutions_delegatesToRepository() {
        when(sandboxExecutionRepository.existsByEnvironmentIdAndStatus(ENV_ID, SandboxExecutionStatus.RUNNING))
                .thenReturn(true);

        assertThat(service.hasRunningExecutions(ENV_ID)).isTrue();
        assertThat(service.hasRunningExecutions(null)).isFalse();
    }

    @Test
    void hasActiveCiOrReviewChecks_delegatesToRepository() {
        when(changeSetRepository.existsActivePendingChecks(
                        ENV_ID,
                        PublishedPrStatus.OPEN,
                        PrChecksState.PENDING,
                        java.util.List.of(SandboxExecutionStatus.RUNNING, SandboxExecutionStatus.IDLE)))
                .thenReturn(true);

        assertThat(service.hasActiveCiOrReviewChecks(ENV_ID)).isTrue();
        assertThat(service.hasActiveCiOrReviewChecks(null)).isFalse();
    }
}
