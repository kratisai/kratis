package com.kratisai.controlplane.service;

import com.kratisai.controlplane.git.credential.GitAuthMaterial;
import com.kratisai.controlplane.git.provider.RepoProvider;
import com.kratisai.controlplane.git.provider.RepoProviderRegistry;
import com.kratisai.controlplane.model.Repository;
import java.net.URI;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RemoteFileReaderService {

    private final GitCredentialResolver credentialResolver;
    private final RepoProviderRegistry providerRegistry;

    public RemoteFileReaderService(GitCredentialResolver credentialResolver, RepoProviderRegistry providerRegistry) {
        this.credentialResolver = credentialResolver;
        this.providerRegistry = providerRegistry;
    }

    @Transactional(readOnly = true)
    public String readFile(Repository repo, String filePath, String branch) {
        if (filePath.contains("..")) {
            throw new IllegalArgumentException("Path traversal is not allowed.");
        }

        GitAuthMaterial auth = credentialResolver.resolve(repo);
        RepoProvider provider = providerRegistry.getProvider(repo);
        return provider.readFile(repo, auth, filePath, branch);
    }

    public static URI buildGitHubContentsUrl(String owner, String repo, String path, String ref) {
        return URI.create("https://api.github.com/repos/" + owner + "/" + repo + "/contents/" + path + "?ref=" + ref);
    }
}
