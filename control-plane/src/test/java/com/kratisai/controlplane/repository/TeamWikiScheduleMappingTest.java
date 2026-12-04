package com.kratisai.controlplane.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.model.TeamWikiSchedule;
import com.kratisai.controlplane.testsupport.SpringIntegrationTest;
import com.kratisai.controlplane.testsupport.TestDataFactory;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

@SpringIntegrationTest
@Transactional
class TeamWikiScheduleMappingTest {

    @Autowired
    private TeamWikiScheduleRepository repository;

    @Autowired
    private TestDataFactory testDataFactory;

    @Test
    void savesFindsUpdatesAndDeletesSchedule() {
        Team team =
                testDataFactory.createDefaultContext("Schedule Team", "repo").team();
        Instant requestedAt = Instant.parse("2026-12-01T10:00:00Z");
        TeamWikiSchedule schedule = new TeamWikiSchedule(team.getId(), requestedAt, "test");
        schedule.setDirtySince(requestedAt.minusSeconds(60));
        schedule.setNotBefore(requestedAt.plusSeconds(3600));

        repository.saveAndFlush(schedule);

        TeamWikiSchedule loaded = repository.findById(team.getId()).orElseThrow();
        assertThat(loaded.getRequestedAt()).isEqualTo(requestedAt);
        assertThat(loaded.getReason()).isEqualTo("test");
        assertThat(loaded.getNotBefore()).isEqualTo(requestedAt.plusSeconds(3600));
        assertThat(loaded.getDirtySince()).isEqualTo(requestedAt.minusSeconds(60));

        loaded.setNotBefore(null);
        repository.saveAndFlush(loaded);
        assertThat(repository.findById(team.getId()).orElseThrow().getNotBefore())
                .isNull();

        repository.deleteByTeamId(team.getId());
        assertThat(repository.findById(team.getId())).isEmpty();
    }

    @Test
    void upsertPendingAtomicallyCreatesAndUpdatesSchedule() {
        Team team = testDataFactory
                .createDefaultContext("Upsert Schedule Team", "repo")
                .team();
        Instant first = Instant.parse("2026-12-01T10:00:00Z");
        Instant second = first.plusSeconds(60);
        Instant deadline = second.plusSeconds(3600);

        repository.upsertPending(team.getId(), first, first.minusSeconds(30), null, "first");
        repository.upsertPending(team.getId(), second, null, deadline, "second");

        TeamWikiSchedule loaded = repository.findById(team.getId()).orElseThrow();
        assertThat(loaded.getRequestedAt()).isEqualTo(second);
        assertThat(loaded.getDirtySince()).isNull();
        assertThat(loaded.getNotBefore()).isEqualTo(deadline);
        assertThat(loaded.getReason()).isEqualTo("second");
    }
}
