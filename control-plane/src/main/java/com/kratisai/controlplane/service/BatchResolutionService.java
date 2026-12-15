package com.kratisai.controlplane.service;

import com.kratisai.controlplane.model.IngestionBatch;
import com.kratisai.controlplane.model.Repository;
import com.kratisai.controlplane.repository.IngestionBatchRepository;
import com.kratisai.controlplane.repository.RepositoryRepository;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class BatchResolutionService {

    private static final Logger logger = LoggerFactory.getLogger(BatchResolutionService.class);

    private static final String NAME_SEPARATORS = "[-_./ ]";

    private final RepositoryRepository repositoryRepository;
    private final IngestionBatchRepository batchRepository;

    public BatchResolutionService(RepositoryRepository repositoryRepository, IngestionBatchRepository batchRepository) {
        this.repositoryRepository = repositoryRepository;
        this.batchRepository = batchRepository;
    }

    @Transactional(readOnly = true)
    public IngestionBatch resolveActiveBatch(UUID teamId, String repoName) {
        Repository repo = resolveRepository(teamId, repoName);
        return batchRepository
                .findByRepositoryIdAndIsActiveTrue(repo.getId())
                .orElseThrow(() ->
                        new IllegalArgumentException("No active ingestion batch for repository '" + repoName + "'"));
    }

    @Transactional(readOnly = true)
    public Repository resolveRepository(UUID teamId, String repoName) {
        if (repoName == null || repoName.isBlank()) {
            throw new IllegalArgumentException("Repository name must not be blank");
        }

        List<Repository> candidates = matchCandidates(teamId, repoName);
        if (candidates.size() == 1) {
            Repository resolved = candidates.getFirst();
            if (!resolved.getName().equals(repoName)) {
                logger.debug("Resolved repository '{}' from caller-supplied name '{}'", resolved.getName(), repoName);
            }
            return resolved;
        }
        if (candidates.size() > 1) {
            String names = candidates.stream().map(Repository::getName).collect(Collectors.joining(", "));
            throw new IllegalArgumentException("Repository '" + repoName + "' is ambiguous for team " + teamId
                    + "; matching repositories: [" + names + "]");
        }
        throw new IllegalArgumentException("Repository '" + repoName + "' not found for team " + teamId);
    }

    private List<Repository> matchCandidates(UUID teamId, String repoName) {
        String requested = normalize(repoName);
        // An empty normalized key contains every stored name, so a separator-only caller
        // ("/", "-") would silently match the whole team; it must yield no candidates.
        if (requested.isEmpty()) {
            return List.of();
        }
        List<Repository> repos = repositoryRepository.findByTeamId(teamId);
        // An exact normalized match wins over containment: without it a caller passing the stored,
        // canonical name of one repo still gets an ambiguity error whenever a sibling repo's
        // normalized name is a prefix of it (stored "foo" vs caller "foo-bar").
        List<Repository> exact = repos.stream()
                .filter(repo -> normalize(repo.getName()).equals(requested))
                .toList();
        if (!exact.isEmpty()) {
            return exact;
        }
        return repos.stream()
                .filter(repo -> matches(normalize(repo.getName()), requested))
                .toList();
    }

    // Bidirectional containment: owner/repo and short-name forms must resolve in both directions,
    // because callers pass either the canonical name or a fragment of it.
    private static boolean matches(String stored, String requested) {
        // A stored name that normalizes to empty (for example "-") would contain-match every caller.
        return !stored.isEmpty() && (stored.contains(requested) || requested.contains(stored));
    }

    private static String normalize(String name) {
        return name.toLowerCase(Locale.ROOT).replaceAll(NAME_SEPARATORS, "");
    }
}
