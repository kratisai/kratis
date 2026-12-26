package com.kratisai.controlplane.websocket.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kratisai.controlplane.api.wsdto.ClientPayload;
import com.kratisai.controlplane.api.wsdto.ClientRpcPayload;
import com.kratisai.controlplane.api.wsdto.JsonRpcInboundRequest;
import com.kratisai.controlplane.api.wsdto.JsonRpcResponse;
import com.kratisai.controlplane.service.ChatSubscriptionRegistry;
import com.kratisai.controlplane.service.ClientSessionRegistry;
import com.kratisai.controlplane.service.SubscriptionRegistry;
import com.kratisai.controlplane.service.WebSocketDispatch;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.quality.Strictness;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

@ExtendWith(MockitoExtension.class)
class ClientWebSocketHandlerTest {

    @Mock
    private SubscriptionRegistry subscriptionRegistry;

    @Mock
    private TaskScheduler cleanupScheduler;

    @Mock
    private ScheduledFuture<?> cleanupFuture;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private ClientSessionRegistry sessionRegistry;
    private ChatSubscriptionRegistry chatSubscriptionRegistry;
    private WebSocketDispatch dispatch;
    private ClientWebSocketHandler handler;

    @BeforeEach
    void setUp() {
        sessionRegistry = new ClientSessionRegistry(subscriptionRegistry);
        chatSubscriptionRegistry = new ChatSubscriptionRegistry();
        dispatch = new WebSocketDispatch(objectMapper, sessionRegistry, subscriptionRegistry, Runnable::run);
        doReturn(cleanupFuture)
                .when(cleanupScheduler)
                .scheduleAtFixedRate(any(Runnable.class), any(Instant.class), any(Duration.class));
        handler = new ClientWebSocketHandler(
                Collections.emptyList(),
                sessionRegistry,
                chatSubscriptionRegistry,
                dispatch,
                objectMapper,
                cleanupScheduler);
    }

    @Test
    void constructor_schedulesPeriodicCleanupOnSharedScheduler() {
        WebSocketSession session = mockSession();
        UUID chatId = UUID.randomUUID();
        AtomicBoolean streamCancelled = new AtomicBoolean(false);
        Sinks.Many<ClientPayload> sink = Sinks.many().unicast().onBackpressureBuffer();
        sessionRegistry.authenticateSession(session, "user-1");
        chatSubscriptionRegistry.subscribeChat("ws-1", chatId);
        dispatch.streamClientResponses(session, 1, sink.asFlux().doOnCancel(() -> streamCancelled.set(true)));
        when(session.isOpen()).thenReturn(false);

        ArgumentCaptor<Runnable> scheduled = ArgumentCaptor.forClass(Runnable.class);
        verify(cleanupScheduler).scheduleAtFixedRate(scheduled.capture(), any(Instant.class), any(Duration.class));

        // The scheduled task cleans up the session registry, chat subscriptions, and active streams.
        assertThat(sessionRegistry.getAuthenticatedSessionCount()).isEqualTo(1);
        assertThat(chatSubscriptionRegistry.isChatSubscribed("ws-1", chatId)).isTrue();
        assertThat(streamCancelled.get()).isFalse();
        scheduled.getValue().run();
        assertThat(sessionRegistry.getAuthenticatedSessionCount()).isEqualTo(0);
        assertThat(chatSubscriptionRegistry.isChatSubscribed("ws-1", chatId)).isFalse();
        assertThat(streamCancelled.get()).isTrue();
    }

    @Test
    void destroy_cancelsScheduledCleanup() {
        handler.destroy();

        verify(cleanupFuture).cancel(false);
    }

    @Test
    void afterConnectionEstablished_shouldRegisterPendingSession() {
        WebSocketSession session = mockSession();

        handler.afterConnectionEstablished(session);

        assertThat(sessionRegistry.getPendingSessionCount()).isEqualTo(1);
        assertThat(sessionRegistry.getAuthenticatedSessionCount()).isEqualTo(0);
    }

    @Test
    void afterConnectionEstablished_shouldWrapSessionInConcurrentDecorator() {
        WebSocketSession session = mockSession();

        handler.afterConnectionEstablished(session);

        WebSocketSession resolved = sessionRegistry.resolveSafeSession(session);
        assertThat(resolved).isInstanceOf(ConcurrentWebSocketSessionDecorator.class);
        assertThat(resolved).isNotSameAs(session);
    }

    @Test
    void handleTextMessage_delegatesToHandlerWithSessionId() throws Exception {
        handler.afterConnectionEstablished(mockSession());
        ClientRpcHandler<ClientRpcPayload.Ping, ClientPayload.PingResult> mockRpcHandler =
                mock(ClientPingRpcHandler.class);
        when(mockRpcHandler.getMethodName()).thenReturn("test.method");
        when(mockRpcHandler.getPayloadType()).thenReturn(ClientRpcPayload.Ping.class);
        when(mockRpcHandler.handle(any(), any(), any())).thenReturn(Flux.empty());
        ClientWebSocketHandler handlerWithMock = new ClientWebSocketHandler(
                List.of(mockRpcHandler),
                sessionRegistry,
                chatSubscriptionRegistry,
                dispatch,
                objectMapper,
                cleanupScheduler);

        WebSocketSession session = mockSession();
        JsonRpcInboundRequest request = new JsonRpcInboundRequest("2.0", "test.method", null, 1);
        String payload = objectMapper.writeValueAsString(request);

        handlerWithMock.handleTextMessage(session, new TextMessage(payload));

        verify(mockRpcHandler).handle(eq("ws-1"), eq(1), any());
    }

    @Test
    void afterConnectionClosed_shouldRemoveSession() {
        WebSocketSession session = mockSession();

        handler.afterConnectionEstablished(session);
        sessionRegistry.authenticateSession(session, "user-1");
        handler.afterConnectionClosed(session, CloseStatus.NORMAL);

        assertThat(sessionRegistry.getAuthenticatedSessionCount()).isEqualTo(0);
    }

    @Test
    void afterConnectionClosed_shouldClearChatAndExecutionSubscriptions() {
        WebSocketSession session = mockSession();
        UUID chatId = UUID.randomUUID();
        UUID executionId = UUID.randomUUID();
        chatSubscriptionRegistry.subscribeChat(session.getId(), chatId);
        chatSubscriptionRegistry.subscribeExecution(session.getId(), executionId);

        handler.afterConnectionClosed(session, CloseStatus.NORMAL);

        assertThat(chatSubscriptionRegistry.isChatSubscribed(session.getId(), chatId))
                .isFalse();
        assertThat(chatSubscriptionRegistry.isExecutionSubscribed(session.getId(), executionId))
                .isFalse();
    }

    @Test
    void handleTextMessage_unknownMethod_shouldReturnMethodNotFound() throws Exception {
        WebSocketSession session = mockSession();
        JsonRpcInboundRequest request = new JsonRpcInboundRequest("2.0", "unknown.method", null, 1);
        String payload = objectMapper.writeValueAsString(request);

        handler.handleTextMessage(session, new TextMessage(payload));

        ArgumentCaptor<TextMessage> captor = ArgumentCaptor.forClass(TextMessage.class);
        verify(session).sendMessage(captor.capture());

        JsonRpcResponse<?> response = objectMapper.readValue(captor.getValue().getPayload(), JsonRpcResponse.class);
        assertThat(response.error()).isNotNull();
        assertThat(response.error().code()).isEqualTo(-32601); // METHOD_NOT_FOUND
    }

    @Test
    void handleTextMessage_invalidJson_shouldReturnInternalError() throws Exception {
        WebSocketSession session = mockSession();

        handler.handleTextMessage(session, new TextMessage("invalid json"));

        ArgumentCaptor<TextMessage> captor = ArgumentCaptor.forClass(TextMessage.class);
        verify(session).sendMessage(captor.capture());

        JsonRpcResponse<?> response = objectMapper.readValue(captor.getValue().getPayload(), JsonRpcResponse.class);
        assertThat(response.error()).isNotNull();
        assertThat(response.error().code()).isEqualTo(-32603); // INTERNAL_ERROR
    }

    @Test
    void getAuthenticatedSessionCount_shouldReturnRegistryCount() {
        WebSocketSession session = mockSession();

        sessionRegistry.authenticateSession(session, "user-1");

        assertThat(handler.getAuthenticatedSessionCount()).isEqualTo(1);
    }

    @Test
    void getPendingSessionCount_shouldReturnRegistryCount() {
        WebSocketSession session = mockSession();

        handler.afterConnectionEstablished(session);

        assertThat(handler.getPendingSessionCount()).isEqualTo(1);
    }

    private WebSocketSession mockSession() {
        WebSocketSession session =
                mock(WebSocketSession.class, Mockito.withSettings().strictness(Strictness.LENIENT));
        when(session.getId()).thenReturn("ws-1");
        when(session.isOpen()).thenReturn(true);
        return session;
    }
}
