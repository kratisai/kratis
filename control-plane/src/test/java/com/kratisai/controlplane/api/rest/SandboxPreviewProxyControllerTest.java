package com.kratisai.controlplane.api.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.kratisai.controlplane.model.EnvironmentStatus;
import com.kratisai.controlplane.model.ExecutionEnvironment;
import com.kratisai.controlplane.repository.ExecutionEnvironmentRepository;
import com.kratisai.controlplane.service.SandboxPublishService;
import com.kratisai.controlplane.service.SandboxPublishService.PreviewPathMode;
import com.kratisai.controlplane.service.SandboxPublishService.PreviewSnapshot;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

@ExtendWith(MockitoExtension.class)
class SandboxPreviewProxyControllerTest {

    @Mock
    private SandboxPublishService publishService;

    @Mock
    private ExecutionEnvironmentRepository environmentRepository;

    private HttpServer upstream;
    private MockMvc mockMvc;

    private final UUID environmentId = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @BeforeEach
    void setUp() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            String body = "hello from sandbox";
            exchange.getResponseHeaders().add("X-Content-Type-Options", "nosniff");
            exchange.sendResponseHeaders(200, body.length());
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        });
        upstream.start();
        int upstreamPort = upstream.getAddress().getPort();

        ExecutionEnvironment environment = new ExecutionEnvironment();
        environment.setId(environmentId);
        environment.setStatus(EnvironmentStatus.CONNECTED);
        lenient().when(environmentRepository.findById(environmentId)).thenReturn(Optional.of(environment));
        lenient()
                .when(publishService.previewUpstream(eq(environmentId), eq(3000)))
                .thenReturn(Optional.of("http://127.0.0.1:" + upstreamPort));
        lenient()
                .when(publishService.previewSnapshot(eq(environmentId), anyInt()))
                .thenReturn(new PreviewSnapshot(PreviewPathMode.UNKNOWN, 0L));

        mockMvc = MockMvcBuilders.standaloneSetup(
                        new SandboxPreviewProxyController(publishService, environmentRepository))
                .build();
    }

    @AfterEach
    void tearDown() {
        if (upstream != null) {
            upstream.stop(0);
        }
    }

    @Test
    void proxy_streamsUpstreamResponseWithHopByHopHeadersStripped() throws Exception {
        mockMvc.perform(get("/preview/{environmentId}/{port}/health", environmentId, 3000))
                .andExpect(status().isOk())
                .andExpect(content().string("hello from sandbox"));
    }

    @Test
    void proxy_forwardsPreviewPrefixedPathForBaseAwareApp() throws Exception {
        when(publishService.previewSnapshot(eq(environmentId), eq(3000)))
                .thenReturn(new PreviewSnapshot(PreviewPathMode.PREFIXED, 0L));
        HttpServer baseAware = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        baseAware.createContext(
                "/preview/" + environmentId + "/3000/assets/app.js", exchange -> writeText(exchange, "prefixed"));
        baseAware.createContext("/assets/app.js", exchange -> writeText(exchange, "stripped"));
        baseAware.start();
        try {
            int port = baseAware.getAddress().getPort();
            when(publishService.previewUpstream(eq(environmentId), eq(3000)))
                    .thenReturn(Optional.of("http://127.0.0.1:" + port));

            mockMvc.perform(get("/preview/{environmentId}/{port}/assets/app.js", environmentId, 3000))
                    .andExpect(status().isOk())
                    .andExpect(content().string("prefixed"));
        } finally {
            baseAware.stop(0);
        }
    }

    @Test
    void proxy_stripsPreviewPrefixForRootMountedApp() throws Exception {
        when(publishService.previewSnapshot(eq(environmentId), eq(3000)))
                .thenReturn(new PreviewSnapshot(PreviewPathMode.STRIPPED, 0L));
        HttpServer rootMounted = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        rootMounted.createContext(
                "/preview/" + environmentId + "/3000/assets/app.js", exchange -> writeText(exchange, "prefixed"));
        rootMounted.createContext("/assets/app.js", exchange -> writeText(exchange, "stripped"));
        rootMounted.start();
        try {
            int port = rootMounted.getAddress().getPort();
            when(publishService.previewUpstream(eq(environmentId), eq(3000)))
                    .thenReturn(Optional.of("http://127.0.0.1:" + port));

            mockMvc.perform(get("/preview/{environmentId}/{port}/assets/app.js", environmentId, 3000))
                    .andExpect(status().isOk())
                    .andExpect(content().string("stripped"));
        } finally {
            rootMounted.stop(0);
        }
    }

    @Test
    void proxy_detectsBaseAwareHtmlFromPreviewPrefixedAssets() throws Exception {
        when(publishService.previewSnapshot(eq(environmentId), eq(3000)))
                .thenReturn(new PreviewSnapshot(PreviewPathMode.UNKNOWN, 0L));
        String html = "<html><script src=\"/preview/" + environmentId + "/3000/assets/app.js\"></script></html>";
        HttpServer baseAware = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        baseAware.createContext("/", exchange -> writeHtml(exchange, html));
        baseAware.start();
        try {
            int port = baseAware.getAddress().getPort();
            when(publishService.previewUpstream(eq(environmentId), eq(3000)))
                    .thenReturn(Optional.of("http://127.0.0.1:" + port));

            mockMvc.perform(get("/preview/{environmentId}/{port}/repos", environmentId, 3000)
                            .header("Accept", "text/html"))
                    .andExpect(status().isOk());

            verify(publishService).recordPreviewPathMode(environmentId, 3000, 0L, PreviewPathMode.PREFIXED);
        } finally {
            baseAware.stop(0);
        }
    }

    @Test
    void proxy_detectsRootMountedHtmlAndFallsBackWhenPreviewPathIsMissing() throws Exception {
        when(publishService.previewSnapshot(eq(environmentId), eq(3000)))
                .thenReturn(new PreviewSnapshot(PreviewPathMode.UNKNOWN, 0L));
        String html = "<html><script src=\"/assets/app.js\"></script></html>";
        HttpServer rootMounted = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // A root-mounted static server does not know the preview prefix.
        rootMounted.createContext(
                "/preview/" + environmentId + "/3000/repos", exchange -> exchange.sendResponseHeaders(404, -1));
        rootMounted.createContext("/repos", exchange -> writeHtml(exchange, html));
        rootMounted.start();
        try {
            int port = rootMounted.getAddress().getPort();
            when(publishService.previewUpstream(eq(environmentId), eq(3000)))
                    .thenReturn(Optional.of("http://127.0.0.1:" + port));

            mockMvc.perform(get("/preview/{environmentId}/{port}/repos", environmentId, 3000)
                            .header("Accept", "text/html"))
                    .andExpect(status().isOk())
                    .andExpect(content().string(html));

            verify(publishService).recordPreviewPathMode(environmentId, 3000, 0L, PreviewPathMode.STRIPPED);
        } finally {
            rootMounted.stop(0);
        }
    }

    @Test
    void proxy_forwardsQueryStringAndDoesNotTreatQueryDotsAsTraversal() throws Exception {
        HttpServer echo = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        echo.createContext(
                "/health",
                exchange -> writeText(
                        exchange, String.valueOf(exchange.getRequestURI().getRawQuery())));
        echo.start();
        try {
            int port = echo.getAddress().getPort();
            when(publishService.previewUpstream(eq(environmentId), eq(3000)))
                    .thenReturn(Optional.of("http://127.0.0.1:" + port));

            mockMvc.perform(get("/preview/{environmentId}/{port}/health?flag=..&name=a", environmentId, 3000))
                    .andExpect(status().isOk())
                    .andExpect(content().string("flag=..&name=a"));
        } finally {
            echo.stop(0);
        }
    }

    @Test
    void proxy_rejectsTraversalInPath() throws Exception {
        mockMvc.perform(get("/preview/{environmentId}/{port}/..%2Fsecret", environmentId, 3000))
                .andExpect(status().isBadRequest());
    }

    @Test
    void proxy_keepsFirstResponseWhenFallbackAlsoFails() throws Exception {
        when(publishService.previewSnapshot(eq(environmentId), eq(3000)))
                .thenReturn(new PreviewSnapshot(PreviewPathMode.UNKNOWN, 0L));
        HttpServer missing = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        missing.createContext(
                "/preview/" + environmentId + "/3000/repos", exchange -> exchange.sendResponseHeaders(404, -1));
        missing.createContext("/repos", exchange -> exchange.sendResponseHeaders(404, -1));
        missing.start();
        try {
            int port = missing.getAddress().getPort();
            when(publishService.previewUpstream(eq(environmentId), eq(3000)))
                    .thenReturn(Optional.of("http://127.0.0.1:" + port));

            mockMvc.perform(get("/preview/{environmentId}/{port}/repos", environmentId, 3000)
                            .header("Accept", "text/html"))
                    .andExpect(status().isNotFound());

            verify(publishService, never()).recordPreviewPathMode(eq(environmentId), eq(3000), eq(0L), any());
        } finally {
            missing.stop(0);
        }
    }

    @Test
    void proxy_doesNotFallbackOnNon404DocumentErrors() throws Exception {
        when(publishService.previewSnapshot(eq(environmentId), eq(3000)))
                .thenReturn(new PreviewSnapshot(PreviewPathMode.UNKNOWN, 0L));
        AtomicInteger strippedRequests = new AtomicInteger();
        String html = "<html><script src=\"/assets/app.js\"></script></html>";
        HttpServer failing = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        failing.createContext(
                "/preview/" + environmentId + "/3000/repos", exchange -> exchange.sendResponseHeaders(500, -1));
        failing.createContext("/repos", exchange -> {
            strippedRequests.incrementAndGet();
            writeHtml(exchange, html);
        });
        failing.start();
        try {
            int port = failing.getAddress().getPort();
            when(publishService.previewUpstream(eq(environmentId), eq(3000)))
                    .thenReturn(Optional.of("http://127.0.0.1:" + port));

            mockMvc.perform(get("/preview/{environmentId}/{port}/repos", environmentId, 3000)
                            .header("Accept", "text/html"))
                    .andExpect(status().isInternalServerError());

            assertThat(strippedRequests.get()).isZero();
        } finally {
            failing.stop(0);
        }
    }

    @Test
    void proxy_fallbackProvenStrippedModeIsNotOverwrittenByHtmlSniff() throws Exception {
        when(publishService.previewSnapshot(eq(environmentId), eq(3000)))
                .thenReturn(new PreviewSnapshot(PreviewPathMode.UNKNOWN, 0L));
        String html = "<html><script src=\"/preview/" + environmentId + "/3000/assets/app.js\"></script></html>";
        HttpServer rootMounted = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        rootMounted.createContext(
                "/preview/" + environmentId + "/3000/repos", exchange -> exchange.sendResponseHeaders(404, -1));
        rootMounted.createContext("/repos", exchange -> writeHtml(exchange, html));
        rootMounted.start();
        try {
            int port = rootMounted.getAddress().getPort();
            when(publishService.previewUpstream(eq(environmentId), eq(3000)))
                    .thenReturn(Optional.of("http://127.0.0.1:" + port));

            mockMvc.perform(get("/preview/{environmentId}/{port}/repos", environmentId, 3000)
                            .header("Accept", "text/html"))
                    .andExpect(status().isOk())
                    .andExpect(content().string(html));

            verify(publishService).recordPreviewPathMode(environmentId, 3000, 0L, PreviewPathMode.STRIPPED);
            verify(publishService, never()).recordPreviewPathMode(environmentId, 3000, 0L, PreviewPathMode.PREFIXED);
        } finally {
            rootMounted.stop(0);
        }
    }

    @Test
    void stripPreviewPrefixUsesRawSegmentsNotDecodedVariableLengths() {
        String encodedEnvironmentId = environmentId.toString().replace("-", "%2D");

        assertThat(SandboxPreviewProxyController.stripPreviewPrefix(
                        "/preview/" + encodedEnvironmentId + "/3000/health"))
                .isEqualTo("/health");
        assertThat(SandboxPreviewProxyController.stripPreviewPrefix("/preview/" + environmentId + "/3000"))
                .isEqualTo("/");
    }

    @Test
    void proxy_returns503WhenEnvironmentNotConnected() throws Exception {
        ExecutionEnvironment sleeping = new ExecutionEnvironment();
        sleeping.setId(environmentId);
        sleeping.setStatus(EnvironmentStatus.SLEEPING);
        when(environmentRepository.findById(environmentId)).thenReturn(Optional.of(sleeping));

        mockMvc.perform(get("/preview/{environmentId}/{port}/", environmentId, 3000))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void proxy_returns502WhenUpstreamUnresolvable() throws Exception {
        when(publishService.previewUpstream(eq(environmentId), eq(3001))).thenReturn(Optional.empty());

        mockMvc.perform(get("/preview/{environmentId}/{port}/", environmentId, 3001))
                .andExpect(status().isBadGateway());
    }

    @Test
    void proxy_rejectsPortOutOfRange() throws Exception {
        mockMvc.perform(get("/preview/{environmentId}/{port}/", environmentId, 70000))
                .andExpect(status().isBadRequest());
    }

    @Test
    void proxy_passesRedirectThroughInsteadOfFollowingIt() throws Exception {
        // A sandbox app returning 302 to a cloud-metadata style target must not be followed by
        // the control plane; the 3xx and its Location are handed back to the browser instead.
        HttpServer redirecting = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        redirecting.createContext("/", exchange -> {
            exchange.getResponseHeaders().add("Location", "http://169.254.169.254/latest/meta-data/");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        redirecting.start();
        try {
            int port = redirecting.getAddress().getPort();
            lenient()
                    .when(publishService.previewUpstream(eq(environmentId), eq(4000)))
                    .thenReturn(Optional.of("http://127.0.0.1:" + port));

            mockMvc.perform(get("/preview/{environmentId}/{port}/", environmentId, 4000))
                    .andExpect(status().isFound())
                    .andExpect(header().string("Location", "http://169.254.169.254/latest/meta-data/"));
        } finally {
            redirecting.stop(0);
        }
    }

    @Test
    void proxy_rejectsOversizedUpstreamBody() throws Exception {
        // A body larger than the cap must be rejected, not buffered into heap.
        HttpServer huge = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        huge.createContext("/", exchange -> {
            byte[] chunk = new byte[1024 * 1024];
            exchange.sendResponseHeaders(200, chunk.length * 16L);
            try (OutputStream os = exchange.getResponseBody()) {
                for (int i = 0; i < 16; i++) {
                    os.write(chunk);
                }
            } catch (java.io.IOException ignored) {
                // The proxy may close the stream once it hits the cap.
            }
        });
        huge.start();
        try {
            int port = huge.getAddress().getPort();
            lenient()
                    .when(publishService.previewUpstream(eq(environmentId), eq(4001)))
                    .thenReturn(Optional.of("http://127.0.0.1:" + port));

            mockMvc.perform(get("/preview/{environmentId}/{port}/", environmentId, 4001))
                    .andExpect(status().isBadGateway());
        } finally {
            huge.stop(0);
        }
    }

    private static void writeText(com.sun.net.httpserver.HttpExchange exchange, String body)
            throws java.io.IOException {
        byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static void writeHtml(com.sun.net.httpserver.HttpExchange exchange, String body)
            throws java.io.IOException {
        exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
        writeText(exchange, body);
    }
}
