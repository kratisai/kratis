package com.kratisai.controlplane.api.wsdto;

import static org.assertj.core.api.Assertions.assertThat;

import com.kratisai.controlplane.api.wsprotocol.Direction;
import com.kratisai.controlplane.api.wsprotocol.MessageKind;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ProtocolDefaultsTest {

    @Test
    void clientRpcPayload_defaultsAreRequestFromWeb() {
        ClientRpcPayload payload = new ClientRpcPayload.Ping();

        assertThat(payload.messageKind()).isEqualTo(MessageKind.REQUEST);
        assertThat(payload.direction()).isEqualTo(Direction.WEB_TO_CONTROL_PLANE);
        assertThat(payload.method()).isEqualTo(ClientRpcPayload.Ping.METHOD);
    }

    @Test
    void environmentRpcPayload_inboundRequestDefaults() {
        EnvironmentRpcPayload payload = new EnvironmentRpcPayload.Heartbeat();

        assertThat(payload.messageKind()).isEqualTo(MessageKind.REQUEST);
        assertThat(payload.direction()).isEqualTo(Direction.CONNECTOR_TO_CONTROL_PLANE);
        assertThat(payload.method()).isEqualTo(EnvironmentRpcPayload.Heartbeat.METHOD);
    }

    @Test
    void environmentRpcPayload_inboundNotificationDefaults() {
        EnvironmentRpcPayload payload = new EnvironmentRpcPayload.Output("line", OutputStream.STDOUT, "exec-1");

        assertThat(payload.messageKind()).isEqualTo(MessageKind.NOTIFICATION);
        assertThat(payload.direction()).isEqualTo(Direction.CONNECTOR_TO_CONTROL_PLANE);
        assertThat(payload.method()).isEqualTo(EnvironmentRpcPayload.Output.METHOD);
    }

    @Test
    void environmentRpcPayload_outboundRequestDefaults() {
        EnvironmentRpcPayload payload = new EnvironmentRpcPayload.Exec("ls", true, "exec-1");

        assertThat(payload.messageKind()).isEqualTo(MessageKind.REQUEST);
        assertThat(payload.direction()).isEqualTo(Direction.CONTROL_PLANE_TO_CONNECTOR);
        assertThat(payload.method()).isEqualTo(EnvironmentRpcPayload.Exec.METHOD);
    }

    @Test
    void environmentRpcPayload_steerAndApplySkillsDefaults() {
        EnvironmentRpcPayload steer = new EnvironmentRpcPayload.Steer("guidance", "exec-1", "prompt-1");
        assertThat(steer.messageKind()).isEqualTo(MessageKind.REQUEST);
        assertThat(steer.direction()).isEqualTo(Direction.CONTROL_PLANE_TO_CONNECTOR);
        assertThat(steer.method()).isEqualTo("env.steer");

        EnvironmentRpcPayload skills = new EnvironmentRpcPayload.ApplySkills(
                "exec-1", List.of(new EnvironmentRpcPayload.ApplySkill("a", "d", "p")));
        assertThat(skills.messageKind()).isEqualTo(MessageKind.REQUEST);
        assertThat(skills.direction()).isEqualTo(Direction.CONTROL_PLANE_TO_CONNECTOR);
        assertThat(skills.method()).isEqualTo("env.apply_skills");
    }

    @Test
    void environmentRpcPayload_steeringAcpPrompt_defaults() {
        EnvironmentRpcPayload prompt = new EnvironmentRpcPayload.AcpPrompt("task", "exec-1");
        assertThat(prompt.messageKind()).isEqualTo(MessageKind.REQUEST);
        assertThat(prompt.direction()).isEqualTo(Direction.CONTROL_PLANE_TO_CONNECTOR);
        assertThat(prompt.method()).isEqualTo("env.acp_prompt");
    }

    @Test
    void environmentRpcPayload_outboundNotificationDefaults() {
        EnvironmentRpcPayload payload =
                new EnvironmentRpcPayload.Checkout("https://github.com/org/repo", "main", Map.of(), "exec-1");

        assertThat(payload.messageKind()).isEqualTo(MessageKind.NOTIFICATION);
        assertThat(payload.direction()).isEqualTo(Direction.CONTROL_PLANE_TO_CONNECTOR);
        assertThat(payload.method()).isEqualTo(EnvironmentRpcPayload.Checkout.METHOD);
    }

    @Test
    void environmentRpcPayload_readFileSliceDefaults() {
        EnvironmentRpcPayload payloadSlice = new EnvironmentRpcPayload.ReadFileSlice("src/A.java", 1, 10, "exec-1");
        assertThat(payloadSlice.messageKind()).isEqualTo(MessageKind.REQUEST);
        assertThat(payloadSlice.direction()).isEqualTo(Direction.CONTROL_PLANE_TO_CONNECTOR);
        assertThat(payloadSlice.method()).isEqualTo(EnvironmentRpcPayload.ReadFileSlice.METHOD);
    }

    @Test
    void environmentRpcPayload_previewDefaults() {
        EnvironmentRpcPayload payload = new EnvironmentRpcPayload.Preview("exec-1", 3000, "Web app", "/health", "note");

        assertThat(payload.messageKind()).isEqualTo(MessageKind.REQUEST);
        assertThat(payload.direction()).isEqualTo(Direction.CONNECTOR_TO_CONTROL_PLANE);
        assertThat(payload.method()).isEqualTo(EnvironmentRpcPayload.Preview.METHOD);
        assertThat(payload.method()).isEqualTo("env.preview");
    }

    @Test
    void environmentRpcPayload_attachmentDefaults() {
        EnvironmentRpcPayload payload = new EnvironmentRpcPayload.Attachment(
                "exec-1", "a1", AttachmentKind.IMAGE, "Shot", "image/png", "iVBORw0KGgo=", "s");

        assertThat(payload.messageKind()).isEqualTo(MessageKind.REQUEST);
        assertThat(payload.direction()).isEqualTo(Direction.CONNECTOR_TO_CONTROL_PLANE);
        assertThat(payload.method()).isEqualTo(EnvironmentRpcPayload.Attachment.METHOD);
        assertThat(payload.method()).isEqualTo("env.attachment");
    }
}
