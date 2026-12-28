package com.kratisai.controlplane.websocket.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.api.wsdto.ClientRpcPayload;
import com.kratisai.controlplane.api.wsdto.JsonRpcErrorCodes;
import com.kratisai.controlplane.api.wsdto.RpcErrorException;
import com.kratisai.controlplane.model.ChatEntity;
import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.repository.ChatRepository;
import com.kratisai.controlplane.repository.TeamMemberRepository;
import com.kratisai.controlplane.service.ActiveTurn;
import com.kratisai.controlplane.service.ChatFluxRegistry;
import com.kratisai.controlplane.service.ChatService;
import com.kratisai.controlplane.service.ClientSessionRegistry;
import com.kratisai.controlplane.service.QueuedPrompt;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

class ClientChatCancelRpcHandlerTest {

    private ChatFluxRegistry chatFluxRegistry;
    private ChatService chatService;
    private ClientSessionRegistry sessionRegistry;
    private TeamMemberRepository teamMemberRepository;
    private ChatRepository chatRepository;
    private ClientChatCancelRpcHandler handler;
    private UUID userId;
    private UUID teamId;
    private UUID chatId;

    @BeforeEach
    void setUp() {
        chatFluxRegistry = new ChatFluxRegistry();
        chatService = mock(ChatService.class);
        sessionRegistry = mock(ClientSessionRegistry.class);
        teamMemberRepository = mock(TeamMemberRepository.class);
        chatRepository = mock(ChatRepository.class);
        handler = new ClientChatCancelRpcHandler(
                chatFluxRegistry, chatService, sessionRegistry, teamMemberRepository, chatRepository);
        userId = UUID.randomUUID();
        teamId = UUID.randomUUID();
        chatId = UUID.randomUUID();
        Team team = new Team("Engineering", "Engineering team");
        team.setId(teamId);
        ChatEntity chat = mock(ChatEntity.class);
        when(chat.getTeam()).thenReturn(team);
        when(chatRepository.findById(chatId)).thenReturn(Optional.of(chat));
        when(sessionRegistry.getUserId("ws-1")).thenReturn(Optional.of(userId.toString()));
        when(teamMemberRepository.existsByTeamIdAndUserId(teamId, userId)).thenReturn(true);
    }

    @Test
    void handle_noActiveTurn_isSilentNoOpReturningEmptyFlux() {
        ClientRpcPayload.ChatCancel params = new ClientRpcPayload.ChatCancel(chatId.toString(), teamId.toString());

        StepVerifier.create(handler.handle("ws-1", 1, params)).verifyComplete();

        assertThat(chatFluxRegistry.containsKey(chatId)).isFalse();
        verify(chatService).verifyChat(chatId, teamId);
    }

    @Test
    void handle_activeTurn_signalsCancelClearsQueueAndReturnsEmptyFlux() {
        ActiveTurn turn = new ActiveTurn();
        chatFluxRegistry.claim(chatId, turn);
        assertThat(turn.enqueue(new QueuedPrompt(teamId, UUID.randomUUID(), "gpt-4o", "queued")))
                .isTrue();
        ClientRpcPayload.ChatCancel params = new ClientRpcPayload.ChatCancel(chatId.toString(), teamId.toString());

        StepVerifier.create(handler.handle("ws-1", 1, params)).verifyComplete();

        assertThat(turn.isCancelled()).isTrue();
        StepVerifier.create(turn.cancelSignal()).verifyComplete();
        assertThat(chatFluxRegistry.handover(chatId, turn)).isInstanceOf(ChatFluxRegistry.Handover.Released.class);
        assertThat(chatFluxRegistry.containsKey(chatId)).isFalse();
    }

    @Test
    void handle_notAuthenticated_throwsNotAuthenticatedError() {
        when(sessionRegistry.getUserId("ws-1")).thenReturn(Optional.empty());
        ClientRpcPayload.ChatCancel params = new ClientRpcPayload.ChatCancel(chatId.toString(), null);

        assertThatThrownBy(() -> handler.handle("ws-1", 1, params))
                .isInstanceOf(RpcErrorException.class)
                .satisfies(ex -> assertThat(((RpcErrorException) ex).error().code())
                        .isEqualTo(JsonRpcErrorCodes.NOT_AUTHENTICATED));
    }

    @Test
    void handle_notTeamMember_throwsNotAuthorisedError() {
        when(teamMemberRepository.existsByTeamIdAndUserId(teamId, userId)).thenReturn(false);
        ClientRpcPayload.ChatCancel params = new ClientRpcPayload.ChatCancel(chatId.toString(), teamId.toString());

        assertThatThrownBy(() -> handler.handle("ws-1", 1, params))
                .isInstanceOf(RpcErrorException.class)
                .satisfies(ex -> assertThat(((RpcErrorException) ex).error().code())
                        .isEqualTo(JsonRpcErrorCodes.NOT_AUTHORIZED));
        verify(chatService, never()).verifyChat(chatId, teamId);
    }

    @Test
    void handle_omittedTeamId_derivesTeamFromChatAndVerifiesAuthorisation() {
        ActiveTurn turn = new ActiveTurn();
        chatFluxRegistry.claim(chatId, turn);
        ClientRpcPayload.ChatCancel params = new ClientRpcPayload.ChatCancel(chatId.toString(), null);

        StepVerifier.create(handler.handle("ws-1", 1, params)).verifyComplete();

        verify(teamMemberRepository).existsByTeamIdAndUserId(teamId, userId);
        verify(chatService).verifyChat(chatId, teamId);
        assertThat(turn.isCancelled()).isTrue();
    }

    @Test
    void handle_omittedTeamId_nonMember_throwsNotAuthorisedAndDoesNotCancel() {
        when(teamMemberRepository.existsByTeamIdAndUserId(teamId, userId)).thenReturn(false);
        ActiveTurn turn = new ActiveTurn();
        chatFluxRegistry.claim(chatId, turn);
        ClientRpcPayload.ChatCancel params = new ClientRpcPayload.ChatCancel(chatId.toString(), null);

        assertThatThrownBy(() -> handler.handle("ws-1", 1, params))
                .isInstanceOf(RpcErrorException.class)
                .satisfies(ex -> assertThat(((RpcErrorException) ex).error().code())
                        .isEqualTo(JsonRpcErrorCodes.NOT_AUTHORIZED));
        verify(chatService, never()).verifyChat(chatId, teamId);
        assertThat(turn.isCancelled()).isFalse();
    }

    @Test
    void handle_chatNotFound_throwsInvalidParams() {
        when(chatRepository.findById(chatId)).thenReturn(Optional.empty());
        ClientRpcPayload.ChatCancel params = new ClientRpcPayload.ChatCancel(chatId.toString(), teamId.toString());

        assertThatThrownBy(() -> handler.handle("ws-1", 1, params))
                .isInstanceOf(RpcErrorException.class)
                .satisfies(ex -> assertThat(((RpcErrorException) ex).error().code())
                        .isEqualTo(JsonRpcErrorCodes.INVALID_PARAMS));
    }

    @Test
    void handle_methodNameAndPayloadType_areCorrect() {
        assertThat(handler.getMethodName()).isEqualTo(ClientRpcPayload.ChatCancel.METHOD);
        assertThat(handler.getPayloadType()).isEqualTo(ClientRpcPayload.ChatCancel.class);
    }
}
