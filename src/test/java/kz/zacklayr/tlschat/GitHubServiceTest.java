package kz.zacklayr.tlschat;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class GitHubServiceTest {
    @Test
    void configurationNeverDisclosesCredentials() {
        GitHubService service = new GitHubService("company/chat", "secret-token", "https://api.github.com");
        assertEquals("{\"configured\":true,\"repository\":\"company/chat\"}", service.configurationJson());
        assertFalse(service.configurationJson().contains("secret-token"));
        assertEquals("{\"configured\":false,\"repository\":\"\"}",
                new GitHubService("bad\"/repo", "token", "unused").configurationJson());
    }

    @Test
    void invalidShaIsRejectedBeforeNetworkRequest() {
        GitHubService service = new GitHubService("company/chat", "token", "http://127.0.0.1:1");
        for (String sha : new String[]{"../secrets", "abc1234?x=y", "short", "abcdefg"}) {
            assertThrows(IllegalArgumentException.class, () -> service.commit(sha));
            assertThrows(IllegalArgumentException.class, () -> service.comment(sha, "hello"));
        }
    }

    @Test
    void fetchesCommitDetailsAndEscapesCommentControlCharacters() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<String> path = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>();
        AtomicReference<String> authorization = new AtomicReference<>();
        String response = "{\"files\":[{\"filename\":\"a.java\",\"patch\":\"+new\"}]}";
        server.createContext("/repos/company/chat/commits/abcdef1", exchange -> {
            path.set(exchange.getRequestURI().toString());
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            GitHubService service = new GitHubService("company/chat", "test-token",
                    "http://127.0.0.1:" + server.getAddress().getPort());
            assertEquals(response, service.commit("abcdef1"));
            assertEquals("/repos/company/chat/commits/abcdef1?per_page=100", path.get());
            assertEquals("Bearer test-token", authorization.get());
            service.comment("abcdef1", "a\tb\n\"quoted\"\\end");
            assertEquals("{\"body\":\"a\\u0009b\\u000a\\\"quoted\\\"\\\\end\"}", body.get());
            assertTrue(path.get().endsWith("/comments"));
        } finally {
            server.stop(0);
        }
    }
}
