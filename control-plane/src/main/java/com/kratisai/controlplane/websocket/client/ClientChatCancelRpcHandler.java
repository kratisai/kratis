package com.kratisai.controlplane.websocket.client;

import com.kratisai.controlplane.api.wsdto.ClientPayload;
import com.kratisai.controlplane.api.wsdto.ClientRpcPayload;
import com.kratisai.controlplane.api.wsdto.JsonRpcError;
import com.kratisai.controlplane.api.wsdto.JsonRpcErrorCodes;
import com.kratisai.controlplane.api.wsdto.RpcErrorException;
import com.kratisai.controlplane.model.ChatEntity;
import com.kratisai.controlplane.repository.ChatRepository;
import com.kratisai.controlplane.repository.TeamMemberRepository;
import com.kratisai.controlplane.service.ActiveTurn;
import com.kratisai.controlplane.service.ChatFluxRegistry;
import com.kratisai.controlplane.service.ChatService;
import com.kratisai.controlplane.service.ClientSessionRegistry;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;

@Component
public class ClientChatCancelRpcHandler
        implements ClientRpcHandler<ClientRpcPayload.ChatCancel, ClientPayload.ChatStreamPayload> {

    private final ChatFluxRegistry chatFluxRegistry;
    private final ChatService chatService;
    private final ClientSessionRegistry sessionRegistry;
    private final TeamMemberRepository teamMemberRepository;
    private final ChatRepository chatRepository;

    public ClientChatCancelRpcHandler(
            ChatFluxRegistry chatFluxRegistry,
            ChatService chatService,
            ClientSessionRegistry sessionRegistry,
            TeamMemberRepository teamMemberRepository,
            ChatRepository chatRepository) {
        this.chatFluxRegistry = chatFluxRegistry;
        this.chatService = chatService;
        this.sessionRegistry = sessionRegistry;
        this.teamMemberRepository = teamMemberRepository;
        this.chatRepository = chatRepository;
    }

    @Override
    public String getMethodName() {
        return ClientRpcPayload.ChatCancel.METHOD;
    }

    @Override
    public Class<ClientRpcPayload.ChatCancel> getPayloadType() {
        return ClientRpcPayload.ChatCancel.class;
    }

    @Override
    public Flux<ClientPayload.ChatStreamPayload> handle(
            String sessionId, Object requestId, ClientRpcPayload.ChatCancel params) {
        String userId = sessionRegistry
                .getUserId(sessionId)
                .orElseThrow(() -> new RpcErrorException(JsonRpcError.NotAuthenticated()));

        UUID chatId;
        try {
            chatId = UUID.fromString(params.chatId());
        } catch (IllegalArgumentException e) {
            throw new RpcErrorException(JsonRpcError.InvalidParams("Invalid chatId: " + params.chatId()));
        }

        ChatEntity chat = chatRepository
                .findById(chatId)
                .orElseThrow(() -> new RpcErrorException(JsonRpcError.InvalidParams("Chat not found: " + chatId)));

        UUID teamId;
        if (params.teamId() != null && !params.teamId().isBlank()) {
            try {
                teamId = UUID.fromString(params.teamId());
            } catch (IllegalArgumentException e) {
                throw new RpcErrorException(JsonRpcError.InvalidParams("Invalid teamId: " + params.teamId()));
            }
        } else {
            teamId = chat.getTeam().getId();
        }

        UUID userIdUuid = UUID.fromString(userId);
        if (!teamMemberRepository.existsByTeamIdAndUserId(teamId, userIdUuid)) {
            throw new RpcErrorException(JsonRpcError.NotAuthorised("Not a member of this team"));
        }
        try {
            chatService.verifyChat(chatId, teamId);
        } catch (ResponseStatusException e) {
            throw new RpcErrorException(
                    new JsonRpcError(JsonRpcErrorCodes.RESOURCE_NOT_FOUND, e.getReason(), e.getMessage()));
        }

        ActiveTurn active = chatFluxRegistry.active(chatId);
        if (active != null) {
            active.cancel();
        }
        return Flux.empty();
    }
}
