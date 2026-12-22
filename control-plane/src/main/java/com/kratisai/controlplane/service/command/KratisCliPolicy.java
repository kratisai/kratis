package com.kratisai.controlplane.service.command;

import com.kratisai.controlplane.api.wsdto.ActivityKind;
import java.util.List;

/**
 * Sandbox CLI commands that reach the control plane through the sidecar shims. They cannot write the
 * repository, so the command itself is approved without a human.
 *
 * <p>The decisions these commands request stay human-gated and are raised as their own HITL
 * requests: the staged team-skill write approval (carries {@code skillWrite}) and the PR
 * consultation question. Approving the invocation does not approve either decision.
 */
public final class KratisCliPolicy {

    private static final List<String> ROOTS = List.of("kratis-share", "kratis-pr", "kratis-skill");

    private KratisCliPolicy() {}

    /** True when the command is command-like and every segment root is a sandbox CLI shim. */
    public static boolean autoApproved(String command, String toolKind) {
        if (!ActivityKind.isCommandLike(toolKind)) {
            return false;
        }
        ShellCommandSplitter.ParseResult parse = ShellCommandSplitter.parse(command);
        if (!parse.fullyParsed() || parse.segments().isEmpty()) {
            return false;
        }
        for (ShellCommandSplitter.ParsedSegment segment : parse.segments()) {
            boolean covered = false;
            for (String root : ROOTS) {
                if (covers(segment.text(), root)) {
                    covered = true;
                    break;
                }
            }
            if (!covered) {
                return false;
            }
        }
        return true;
    }

    /** A root covers a segment when the segment equals it or continues past a whitespace boundary. */
    private static boolean covers(String segment, String root) {
        if (!segment.startsWith(root)) {
            return false;
        }
        return segment.length() == root.length() || Character.isWhitespace(segment.charAt(root.length()));
    }
}
