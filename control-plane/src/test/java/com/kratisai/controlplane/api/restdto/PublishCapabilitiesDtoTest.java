package com.kratisai.controlplane.api.restdto;

import static org.assertj.core.api.Assertions.assertThat;

import com.kratisai.controlplane.model.RepositoryType;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class PublishCapabilitiesDtoTest {

    @Test
    void missingVerdictDefaultsToUnknown() {
        PublishCapabilitiesDto dto = capabilities(null, null);

        assertThat(dto.rebaseVerdict()).isEqualTo(PublishCapabilitiesDto.RebaseVerdict.UNKNOWN);
        assertThat(dto.rebaseConflictPaths()).isEmpty();
    }

    @Test
    void copiesConflictPathsDefensively() {
        List<String> paths = new ArrayList<>(List.of("src/a.ts"));
        PublishCapabilitiesDto dto = capabilities(PublishCapabilitiesDto.RebaseVerdict.AGENT, paths);
        paths.add("src/b.ts");

        assertThat(dto.rebaseConflictPaths()).containsExactly("src/a.ts");
    }

    private static PublishCapabilitiesDto capabilities(
            PublishCapabilitiesDto.RebaseVerdict verdict, List<String> conflictPaths) {
        return new PublishCapabilitiesDto(
                true,
                RepositoryType.GITHUB,
                "main",
                null,
                "title",
                "body",
                null,
                false,
                false,
                null,
                List.of(),
                List.of(),
                false,
                null,
                verdict,
                conflictPaths,
                true,
                0,
                0,
                false,
                new PublishCapabilitiesDto.ChangeSetSummaryDto(0, 0, List.of(), "digest"),
                PublishCapabilitiesDto.TargetDto.openPr("feat"),
                "digest");
    }
}
