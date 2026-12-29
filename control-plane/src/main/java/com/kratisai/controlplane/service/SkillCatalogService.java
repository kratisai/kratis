package com.kratisai.controlplane.service;

import com.kratisai.controlplane.model.SkillScope;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class SkillCatalogService {

    private static final Logger logger = LoggerFactory.getLogger(SkillCatalogService.class);
    private static final int MAX_INSTRUCTIONS_CHARS = 40_000;
    private static final String TRUNCATION_SUFFIX = "\n[truncated]";

    private final SkillResolverService skillResolverService;
    private final BlobStorageService blobStorageService;

    public SkillCatalogService(SkillResolverService skillResolverService, BlobStorageService blobStorageService) {
        this.skillResolverService = skillResolverService;
        this.blobStorageService = blobStorageService;
    }

    public List<SkillDefinition> list(UUID teamId, SkillScope scope) {
        try {
            return skillResolverService.resolveCatalog(teamId, scope);
        } catch (RuntimeException e) {
            logger.warn("Unable to list skills for team {} in scope {}: {}", teamId, scope, e.getMessage());
            return List.of();
        }
    }

    public Optional<String> readInstructions(SkillDefinition skill) {
        Objects.requireNonNull(skill, "skill is required");
        try {
            String instructions =
                    switch (skill.source()) {
                        case INSTALLATION -> readInstallationInstructions(skill.path());
                        case TEAM -> readTeamInstructions(skill.path());
                    };
            return Optional.of(truncate(instructions));
        } catch (IOException | RuntimeException e) {
            logger.warn("Unable to read instructions for skill '{}': {}", skill.name(), e.getMessage());
            return Optional.empty();
        }
    }

    public String formatCatalogForPrompt(List<SkillDefinition> skills) {
        if (skills.isEmpty()) {
            return "";
        }
        StringBuilder catalog = new StringBuilder("## Available Skills\n\n");
        for (SkillDefinition skill : skills) {
            catalog.append("- **")
                    .append(skill.name())
                    .append("**: ")
                    .append(skill.description())
                    .append('\n');
        }
        return catalog.toString().stripTrailing();
    }

    private static String readInstallationInstructions(Path path) throws IOException {
        Path skillFile = Files.isRegularFile(path) ? path : path.resolve("SKILL.md");
        return Files.readString(skillFile, StandardCharsets.UTF_8);
    }

    private String readTeamInstructions(Path blobPath) throws IOException {
        byte[] archive = blobStorageService.getObjectBytes(blobPath.toString());
        if (archive == null) {
            throw new IOException("Skill archive not found: " + blobPath);
        }
        try (GzipCompressorInputStream gzip = new GzipCompressorInputStream(new ByteArrayInputStream(archive));
                TarArchiveInputStream tar = new TarArchiveInputStream(gzip)) {
            TarArchiveEntry entry;
            while ((entry = tar.getNextEntry()) != null) {
                String name = entry.getName();
                if (!entry.isDirectory() && isSkillFileEntry(name)) {
                    return readBoundedInstructions(tar);
                }
            }
        }
        throw new IOException("Skill archive has no SKILL.md: " + blobPath);
    }

    private static String readBoundedInstructions(TarArchiveInputStream tar) throws IOException {
        StringBuilder content = new StringBuilder(MAX_INSTRUCTIONS_CHARS);
        char[] buffer = new char[8192];
        try (InputStreamReader reader = new InputStreamReader(tar, StandardCharsets.UTF_8)) {
            int total = 0;
            while (total <= MAX_INSTRUCTIONS_CHARS) {
                int limit = Math.min(buffer.length, MAX_INSTRUCTIONS_CHARS + 1 - total);
                int read = reader.read(buffer, 0, limit);
                if (read < 0) {
                    break;
                }
                content.append(buffer, 0, read);
                total += read;
            }
        }
        return content.toString();
    }

    private static boolean isSkillFileEntry(String name) {
        return name.replace('\\', '/').equals("SKILL.md");
    }

    private static String truncate(String instructions) {
        if (instructions.length() <= MAX_INSTRUCTIONS_CHARS) {
            return instructions;
        }
        return instructions.substring(0, MAX_INSTRUCTIONS_CHARS) + TRUNCATION_SUFFIX;
    }
}
