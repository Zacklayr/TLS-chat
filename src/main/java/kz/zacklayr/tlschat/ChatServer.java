package kz.zacklayr.tlschat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.Filter;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import javax.net.ssl.SSLContext;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.UUID;

public final class ChatServer implements AutoCloseable {
    private static final long MAX_ATTACHMENT_BYTES = 25L * 1024 * 1024;
    private static final long MAX_JSON_BODY_BYTES = 64L * 1024;
    private static final int MAX_LOGIN_FAILURES = 5;
    private static final long LOGIN_BLOCK_SECONDS = 15 * 60;
    private final HttpServer server;
    private final ChatRepository repository;
    private final CorporateRepository corporateRepository;
    private final AttachmentStorage attachmentStorage;
    private final GitHubService githubService = new GitHubService();
    private final ScheduledExecutorService scheduledCallDispatcher = Executors.newSingleThreadScheduledExecutor();
    private final Map<String, LoginThrottle> loginThrottle = new ConcurrentHashMap<>();
    private final AtomicLong lastThrottleCleanupMillis = new AtomicLong();
    private final Map<String, BrowserHandoff> browserHandoffs = new ConcurrentHashMap<>();
    private final WebSocketTicketStore webSocketTickets = new WebSocketTicketStore();
    private ChatWebSocketServer webSocketServer;
    private final Integer explicitWebsocketPort;
    private final String bindHost;
    private final java.util.concurrent.ExecutorService httpWorkers = Executors.newVirtualThreadPerTaskExecutor();
    private boolean closed;
    private boolean started;

    public ChatServer(int port, Path database) throws IOException, SQLException {
        this(port, database, null, null);
    }

    ChatServer(int port, Path database, Integer websocketPort, String bindHost) throws IOException, SQLException {
        this.explicitWebsocketPort = websocketPort;
        this.bindHost = bindHost;
        String databaseUrl = System.getenv("DATABASE_URL");
        repository = new ChatRepository(databaseUrl == null || databaseUrl.isBlank()
                ? "jdbc:sqlite:" + database.toAbsolutePath()
                : databaseUrl);
        corporateRepository = new CorporateRepository(databaseUrl == null || databaseUrl.isBlank()
                ? "jdbc:sqlite:" + database.toAbsolutePath() : databaseUrl, repository);
        attachmentStorage = AttachmentStorage.fromEnvironment();
        try {
            server = createServer(port);
        } catch (IOException | RuntimeException e) {
            attachmentStorage.close();
            repository.close();
            throw e;
        }
        registerApiContext("/api/registration", this::handleRegistration, MAX_JSON_BODY_BYTES);
        registerApiContext("/api/login", this::handleLogin, MAX_JSON_BODY_BYTES);
        registerApiContext("/api/browser-handoff", this::handleBrowserHandoff, MAX_JSON_BODY_BYTES);
        registerApiContext("/api/realtime-ticket", this::handleRealtimeTicket, MAX_JSON_BODY_BYTES);
        registerApiContext("/api/logout", this::handleLogout, MAX_JSON_BODY_BYTES);
        registerApiContext("/health", this::handleHealth, MAX_JSON_BODY_BYTES);
        registerApiContext("/api/files", this::handleFiles, MAX_ATTACHMENT_BYTES);
        registerApiContext("/api/calls", this::handleCalls, MAX_JSON_BODY_BYTES);
        registerApiContext("/api/profile", this::handleProfile, MAX_JSON_BODY_BYTES);
        registerApiContext("/api/notifications", this::handleNotifications, MAX_JSON_BODY_BYTES);
        registerApiContext("/api/registrar", this::handleRegistrar, MAX_JSON_BODY_BYTES);
        registerApiContext("/api/admin", this::handleAdmin, MAX_JSON_BODY_BYTES);
        registerApiContext("/api/chats", this::handleChats, MAX_JSON_BODY_BYTES);
        registerApiContext("/api/users", this::handleUsers, MAX_JSON_BODY_BYTES);
        registerApiContext("/api/corporate", new CorporateApi(corporateRepository), MAX_JSON_BODY_BYTES);
        server.createContext("/photos", this::handlePhotos);
        server.createContext("/", this::handlePage);
        server.setExecutor(httpWorkers);
    }

    private void registerApiContext(String path, com.sun.net.httpserver.HttpHandler handler, long maxBytes) {
        HttpContext context = server.createContext(path, handler);
        context.getFilters().add(new MaxRequestBodyFilter(maxBytes));
    }

    private static final class MaxRequestBodyFilter extends Filter {
        private final long maxBytes;

        private MaxRequestBodyFilter(long maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public String description() {
            return "Reject request bodies larger than the endpoint limit";
        }

        @Override
        public void doFilter(HttpExchange exchange, Chain chain) throws IOException {
            String contentLength = exchange.getRequestHeaders().getFirst("Content-Length");
            if (contentLength != null) {
                try {
                    if (Long.parseLong(contentLength) > maxBytes) {
                        writeJson(exchange, 413, "{\"error\":\"Request body is too large\"}");
                        return;
                    }
                } catch (NumberFormatException ignored) {
                    writeJson(exchange, 400, "{\"error\":\"Invalid Content-Length\"}");
                    return;
                }
            }
            if (contentLength == null && maxBytes <= MAX_JSON_BODY_BYTES
                    && !"GET".equalsIgnoreCase(exchange.getRequestMethod())
                    && !"HEAD".equalsIgnoreCase(exchange.getRequestMethod())) {
                byte[] body = exchange.getRequestBody().readNBytes((int) maxBytes + 1);
                if (body.length > maxBytes) {
                    writeJson(exchange, 413, "{\"error\":\"Request body is too large\"}");
                    return;
                }
                exchange.setStreams(new ByteArrayInputStream(body), exchange.getResponseBody());
            }
            chain.doFilter(exchange);
        }
    }

    private HttpServer createServer(int port) throws IOException {
        String keyStore = System.getenv("TLS_KEYSTORE");
        String keyStorePassword = System.getenv("TLS_PASSWORD");
        if (keyStore == null || keyStore.isBlank()) {
            return HttpServer.create(new InetSocketAddress(bindHost == null ? "0.0.0.0" : bindHost, port), 0);
        }
        if (keyStorePassword == null || keyStorePassword.isBlank()) {
            throw new IllegalStateException("TLS_PASSWORD is required when TLS_KEYSTORE is configured");
        }
        try {
            SSLContext sslContext = SslContextFactory.serverContext(
                    Path.of(keyStore), keyStorePassword.toCharArray());
            HttpsServer httpsServer = HttpsServer.create(new InetSocketAddress(bindHost == null ? "0.0.0.0" : bindHost, port), 0);
            httpsServer.setHttpsConfigurator(new HttpsConfigurator(sslContext) {
                @Override
                public void configure(HttpsParameters parameters) {
                    parameters.setProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
                    parameters.setNeedClientAuth(false);
                }
            });
            return httpsServer;
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("Could not initialize TLS server", e);
        }
    }

    private ChatRepository.UserAccount authenticatedUser(HttpExchange exchange) throws SQLException {
        String token = sessionToken(exchange);
        if (token == null) {
            return null;
        }
        ChatRepository.Session session = repository.findSession(token);
        return session == null || !"USER".equals(session.role())
                ? null : repository.findApprovedUser(session.username());
    }

    private void handleLogin(HttpExchange exchange) throws IOException {
        try {
            if (!"POST".equals(exchange.getRequestMethod())) {
                writeJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String username = jsonValue(body, "username").trim().toLowerCase(Locale.ROOT);
            String throttleKey = loginThrottleKey(exchange, username);
            if (!loginAllowed(throttleKey)) {
                writeJson(exchange, 429, "{\"error\":\"Too many failed login attempts; try again later\"}");
                return;
            }
            ChatRepository.UserAccount account;
            try {
                account = repository.authenticate(username, jsonValue(body, "password"));
            } catch (IllegalArgumentException e) {
                recordLoginFailure(throttleKey);
                throw e;
            }
            loginThrottle.remove(throttleKey);
            String token = repository.createSession("USER", account.username());
            repository.updatePresence(account.username(), "online");
            setSessionCookie(exchange, token, 86400);
            writeJson(exchange, 200, "{\"token\":\"" + token + "\",\"username\":\"" +
                    escape(account.username()) + "\",\"displayName\":\"" +
                    escape(account.displayName()) + "\",\"profession\":\"" +
                    escape(account.profession()) + "\",\"workplace\":\"" +
                    escape(account.workplace()) + "\",\"region\":\"" +
                    escape(account.region()) + "\",\"permissions\":\"" +
                    escape(account.permissions()) + "\"}");
        } catch (IllegalArgumentException e) {
            writeJson(exchange, 401, "{\"error\":\"" + escape(e.getMessage()) + "\"}");
        } catch (SQLException e) {
            writeJson(exchange, 500, "{\"error\":\"Database error\"}");
        } finally {
            exchange.close();
        }
    }

    private void handleBrowserHandoff(HttpExchange exchange) throws IOException {
        try {
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            if ("POST".equals(exchange.getRequestMethod())) {
                ChatRepository.UserAccount account = authenticatedUser(exchange);
                if (account == null) {
                    writeJson(exchange, 401, "{\"error\":\"Login required\"}");
                    return;
                }
                Instant now = Instant.now();
                browserHandoffs.entrySet().removeIf(entry -> !entry.getValue().expiresAt().isAfter(now));
                String code = UUID.randomUUID().toString().replace("-", "");
                browserHandoffs.put(code, new BrowserHandoff(account, now.plusSeconds(60)));
                writeJson(exchange, 201, "{\"code\":\"" + code + "\",\"expiresInSeconds\":60}");
                return;
            }
            if ("GET".equals(exchange.getRequestMethod())) {
                String code = queryParameter(exchange.getRequestURI().getRawQuery(), "code");
                BrowserHandoff handoff = browserHandoffs.remove(code);
                if (handoff == null || !handoff.expiresAt().isAfter(Instant.now())) {
                    writeJson(exchange, 410, "{\"error\":\"Handoff code expired or already used\"}");
                    return;
                }
                String token = repository.createSession("USER", handoff.account().username());
                setSessionCookie(exchange, token, 86400);
                writeJson(exchange, 200, loginJson(token, handoff.account()));
                return;
            }
            writeJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
        } catch (SQLException e) {
            writeJson(exchange, 500, "{\"error\":\"Database error\"}");
        } catch (IllegalArgumentException e) {
            writeJson(exchange, 400, "{\"error\":\"Invalid handoff code\"}");
        } finally {
            exchange.close();
        }
    }

    private static String loginJson(String token, ChatRepository.UserAccount account) {
        return "{\"token\":\"" + escape(token) + "\",\"username\":\"" +
                escape(account.username()) + "\",\"displayName\":\"" +
                escape(account.displayName()) + "\",\"profession\":\"" +
                escape(account.profession()) + "\",\"workplace\":\"" +
                escape(account.workplace()) + "\",\"region\":\"" +
                escape(account.region()) + "\",\"permissions\":\"" +
                escape(account.permissions()) + "\"}";
    }

    private void handleRealtimeTicket(HttpExchange exchange) throws IOException {
        try {
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            if (!"POST".equals(exchange.getRequestMethod())) {
                writeJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
                return;
            }
            ChatRepository.UserAccount account = authenticatedUser(exchange);
            if (account == null) {
                writeJson(exchange, 401, "{\"error\":\"Login required\"}");
                return;
            }
            String ticket = webSocketTickets.issue(account.username());
            writeJson(exchange, 201, "{\"ticket\":\"" + ticket + "\",\"expiresInSeconds\":"
                    + WebSocketTicketStore.lifetimeSeconds() + "}");
        } catch (SQLException e) {
            writeJson(exchange, 500, "{\"error\":\"Database error\"}");
        } finally {
            exchange.close();
        }
    }

    private static String queryParameter(String query, String name) {
        if (query == null || query.isBlank()) return "";
        for (String part : query.split("&")) {
            int separator = part.indexOf('=');
            String key = separator < 0 ? part : part.substring(0, separator);
            if (name.equals(URLDecoder.decode(key, StandardCharsets.UTF_8))) {
                return separator < 0 ? "" : URLDecoder.decode(part.substring(separator + 1), StandardCharsets.UTF_8);
            }
        }
        return "";
    }

    private String loginThrottleKey(HttpExchange exchange, String username) {
        String address = exchange.getRemoteAddress().getAddress() == null
                ? "unknown" : exchange.getRemoteAddress().getAddress().getHostAddress();
        return address + "|" + username;
    }

    private boolean loginAllowed(String key) {
        cleanupLoginThrottle();
        LoginThrottle state = loginThrottle.get(key);
        if (state == null) return true;
        if (!Instant.MIN.equals(state.blockedUntil())) {
            if (state.blockedUntil().isAfter(Instant.now())) return false;
            loginThrottle.remove(key, state);
        }
        return true;
    }

    private void recordLoginFailure(String key) {
        loginThrottle.compute(key, (ignored, current) -> {
            int failures = current == null ? 1 : current.failures() + 1;
            Instant blockedUntil = failures >= MAX_LOGIN_FAILURES
                    ? Instant.now().plusSeconds(LOGIN_BLOCK_SECONDS) : Instant.MIN;
            return new LoginThrottle(failures, blockedUntil);
        });
    }

    private void cleanupLoginThrottle() {
        long nowMillis = System.currentTimeMillis();
        long lastCleanup = lastThrottleCleanupMillis.get();
        if (loginThrottle.size() < 4096
                || nowMillis - lastCleanup < TimeUnit.MINUTES.toMillis(1)
                || !lastThrottleCleanupMillis.compareAndSet(lastCleanup, nowMillis)) {
            return;
        }
        Instant now = Instant.now();
        loginThrottle.entrySet().removeIf(entry -> {
            Instant blockedUntil = entry.getValue().blockedUntil();
            return Instant.MIN.equals(blockedUntil) || !blockedUntil.isAfter(now);
        });
    }

    private void handleLogout(HttpExchange exchange) throws IOException {
        try {
            if (!"POST".equals(exchange.getRequestMethod())) {
                writeJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
                return;
            }
            String token = sessionToken(exchange);
            if (token != null) {
                ChatRepository.Session session = repository.findSession(token);
                if (session != null && session.username() != null && !session.username().isBlank()) {
                    if (webSocketServer == null || !webSocketServer.hasActiveUser(session.username())) {
                        repository.updatePresence(session.username(), "offline");
                    }
                }
                repository.deleteSession(token);
            }
            clearSessionCookie(exchange);
            writeJson(exchange, 204, "");
        } catch (SQLException e) {
            writeJson(exchange, 500, "{\"error\":\"Database error\"}");
        } finally {
            exchange.close();
        }
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        try {
            if (!"GET".equals(exchange.getRequestMethod())) {
                writeJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
                return;
            }
            boolean healthy = repository.isHealthy();
            writeJson(exchange, healthy ? 200 : 503,
                    healthy ? "{\"status\":\"ok\"}" : "{\"status\":\"unavailable\"}");
        } finally {
            exchange.close();
        }
    }

    private void handleProfile(HttpExchange exchange) throws IOException {
        try {
            ChatRepository.UserAccount account = authenticatedUser(exchange);
            if (account == null) {
                writeJson(exchange, 401, "{\"error\":\"Login required\"}");
                return;
            }
            if ("GET".equals(exchange.getRequestMethod())) {
                writeJson(exchange, 200, profileJson(repository.findProfile(account.username())));
                return;
            }
            if ("PUT".equals(exchange.getRequestMethod()) || "POST".equals(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String about = optionalJsonValue(body, "about", "");
                String presence = optionalJsonValue(body, "presence", "online");
                writeJson(exchange, 200, profileJson(repository.updateProfile(account.username(), about, presence)));
                return;
            }
            writeJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
        } catch (IllegalArgumentException e) {
            writeJson(exchange, 400, "{\"error\":\"" + escape(e.getMessage()) + "\"}");
        } catch (SQLException e) {
            writeJson(exchange, 500, "{\"error\":\"Database error\"}");
        } finally {
            exchange.close();
        }
    }

    private void handleNotifications(HttpExchange exchange) throws IOException {
        try {
            ChatRepository.UserAccount account = authenticatedUser(exchange);
            if (account == null) {
                writeJson(exchange, 401, "{\"error\":\"Login required\"}");
                return;
            }
            String path = exchange.getRequestURI().getPath();
            if ("/api/notifications".equals(path) && "GET".equals(exchange.getRequestMethod())) {
                writeJson(exchange, 200, notificationsJson(repository.findNotifications(account.username())));
                return;
            }
            String prefix = "/api/notifications/";
            if (path.startsWith(prefix) && path.endsWith("/read") && "POST".equals(exchange.getRequestMethod())) {
                String id = URLDecoder.decode(path.substring(prefix.length(), path.length() - "/read".length()), StandardCharsets.UTF_8);
                repository.markNotificationRead(id, account.username());
                writeJson(exchange, 204, "");
                return;
            }
            writeJson(exchange, 404, "{\"error\":\"Not found\"}");
        } catch (IllegalArgumentException e) {
            writeJson(exchange, 400, "{\"error\":\"" + escape(e.getMessage()) + "\"}");
        } catch (SQLException e) {
            writeJson(exchange, 500, "{\"error\":\"Database error\"}");
        } finally {
            exchange.close();
        }
    }

    private void handleFiles(HttpExchange exchange) throws IOException {
        ChatRepository.Attachment attachment = null;
        try {
            ChatRepository.UserAccount account = authenticatedUser(exchange);
            if (account == null) {
                writeJson(exchange, 401, "{\"error\":\"Login required\"}");
                return;
            }
            String path = exchange.getRequestURI().getPath();
            if ("/api/files".equals(path) && "POST".equals(exchange.getRequestMethod())) {
                String chatId = queryValue(exchange.getRequestURI().getRawQuery(), "chatId");
                if (!repository.isChatMember(chatId, account.username())) {
                    writeJson(exchange, 403, "{\"error\":\"Chat is not available\"}");
                    return;
                }
                String originalName = exchange.getRequestHeaders().getFirst("X-Filename");
                if (originalName == null || originalName.isBlank()) {
                    throw new IllegalArgumentException("X-Filename is required");
                }
                originalName = Path.of(originalName).getFileName().toString().trim();
                if (originalName.isBlank() || originalName.length() > 180) {
                    throw new IllegalArgumentException("Invalid file name");
                }
                String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
                if (contentType == null || contentType.isBlank()) {
                    contentType = "application/octet-stream";
                }
                byte[] data = exchange.getRequestBody().readNBytes((int) MAX_ATTACHMENT_BYTES + 1);
                if (data.length > MAX_ATTACHMENT_BYTES) {
                    writeJson(exchange, 413, "{\"error\":\"File is too large (maximum 25 MB)\"}");
                    return;
                }
                String storedName = java.util.UUID.randomUUID() + "-" + safeExtension(originalName);
                attachmentStorage.put(storedName, data, contentType);
                try {
                    attachment = repository.createAttachment(chatId, account.username(), originalName,
                            storedName, contentType, data.length);
                } catch (RuntimeException | SQLException e) {
                    attachmentStorage.delete(storedName);
                    throw e;
                }
                writeJson(exchange, 201, attachmentJson(attachment));
                return;
            }
            String prefix = "/api/files/";
            if (path.startsWith(prefix) && "GET".equals(exchange.getRequestMethod())) {
                String id = URLDecoder.decode(path.substring(prefix.length()), StandardCharsets.UTF_8);
                attachment = repository.findAttachment(id);
                if (attachment == null || !repository.isChatMember(attachment.chatId(), account.username())) {
                    writeJson(exchange, 404, "{\"error\":\"File not found\"}");
                    return;
                }
                byte[] data;
                try {
                    data = attachmentStorage.get(attachment.storedName());
                } catch (IOException e) {
                    writeJson(exchange, 404, "{\"error\":\"File not found\"}");
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type", attachment.contentType());
                String downloadName = attachment.originalName().replaceAll("[\\\"\\r\\n]", "_");
                boolean inlineMedia = attachment.contentType().toLowerCase(Locale.ROOT).startsWith("image/")
                        || attachment.contentType().toLowerCase(Locale.ROOT).startsWith("video/")
                        || attachment.contentType().toLowerCase(Locale.ROOT).startsWith("audio/");
                exchange.getResponseHeaders().set("Content-Disposition", (inlineMedia ? "inline" : "attachment")
                        + "; filename=\"" + downloadName + "\"");
                securityHeaders(exchange);
                exchange.sendResponseHeaders(200, data.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(data);
                }
                return;
            }
            writeJson(exchange, 404, "{\"error\":\"Not found\"}");
        } catch (IllegalArgumentException e) {
            writeJson(exchange, 400, "{\"error\":\"" + escape(e.getMessage()) + "\"}");
        } catch (SQLException e) {
            writeJson(exchange, 500, "{\"error\":\"Database error\"}");
        } finally {
            exchange.close();
        }
    }

    private void handleCalls(HttpExchange exchange) throws IOException {
        try {
            ChatRepository.UserAccount account = authenticatedUser(exchange);
            if (account == null) {
                writeJson(exchange, 401, "{\"error\":\"Login required\"}");
                return;
            }
            String path = exchange.getRequestURI().getPath();
            if ("/api/calls/ice-servers".equals(path) && "GET".equals(exchange.getRequestMethod())) {
                writeJson(exchange, 200, iceServersJson());
                return;
            }
            if ("/api/calls".equals(path) && "POST".equals(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                ChatRepository.Call call = repository.createCall(
                        jsonValue(body, "chatId"), account.username(), jsonValue(body, "username"),
                        jsonValue(body, "mediaType"));
                writeJson(exchange, 201, callJson(call));
                return;
            }
            if ("/api/calls/incoming".equals(path) && "GET".equals(exchange.getRequestMethod())) {
                writeJson(exchange, 200, callsJson(repository.findIncomingCalls(account.username())));
                return;
            }
            if ("/api/calls/history".equals(path) && "GET".equals(exchange.getRequestMethod())) {
                String limitValue = queryValue(exchange.getRequestURI().getRawQuery(), "limit");
                int limit = limitValue.isBlank() ? 50 : Integer.parseInt(limitValue);
                writeJson(exchange, 200, callsJson(repository.findCallHistory(account.username(), limit)));
                return;
            }
            if ("/api/calls/scheduled".equals(path) && "GET".equals(exchange.getRequestMethod())) {
                writeJson(exchange, 200, scheduledCallsJson(repository.findScheduledCalls(account.username())));
                return;
            }
            if ("/api/calls/scheduled".equals(path) && "POST".equals(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                ChatRepository.ScheduledCall scheduled = repository.scheduleCall(
                        jsonValue(body, "chatId"), account.username(), jsonValue(body, "username"),
                        jsonValue(body, "mediaType"), Instant.parse(jsonValue(body, "scheduledAt")));
                writeJson(exchange, 201, scheduledCallJson(scheduled));
                return;
            }
            String scheduledPrefix = "/api/calls/scheduled/";
            if (path.startsWith(scheduledPrefix) && "POST".equals(exchange.getRequestMethod())) {
                ChatRepository.ScheduledCall scheduled = repository.cancelScheduledCall(
                        URLDecoder.decode(path.substring(scheduledPrefix.length()), StandardCharsets.UTF_8), account.username());
                writeJson(exchange, 200, scheduledCallJson(scheduled));
                return;
            }
            String prefix = "/api/calls/";
            if (!path.startsWith(prefix)) {
                writeJson(exchange, 404, "{\"error\":\"Not found\"}");
                return;
            }
            String remainder = path.substring(prefix.length());
            int slash = remainder.indexOf('/');
            String callId = slash < 0 ? remainder : remainder.substring(0, slash);
            if (callId.isBlank()) {
                writeJson(exchange, 404, "{\"error\":\"Call not found\"}");
                return;
            }
            if (slash < 0 && "GET".equals(exchange.getRequestMethod())) {
                ChatRepository.Call call = repository.findCall(callId);
                if (call == null || (!account.username().equals(call.caller()) && !account.username().equals(call.callee()))) {
                    writeJson(exchange, 404, "{\"error\":\"Call not found\"}");
                    return;
                }
                writeJson(exchange, 200, callJson(call));
                return;
            }
            if (slash > 0 && "/events".equals(remainder.substring(slash))
                    && "GET".equals(exchange.getRequestMethod())) {
                long after = 0;
                String afterValue = queryValue(exchange.getRequestURI().getRawQuery(), "after");
                if (!afterValue.isBlank()) {
                    after = Long.parseLong(afterValue);
                }
                writeJson(exchange, 200, callEventsJson(repository.findCallEvents(callId, account.username(), after)));
                return;
            }
            if (slash > 0 && "/events".equals(remainder.substring(slash))
                    && "POST".equals(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                ChatRepository.CallEvent event = repository.addCallEvent(callId, account.username(),
                        jsonValue(body, "type"), jsonValue(body, "payload"));
                writeJson(exchange, 201, callEventJson(event));
                return;
            }
            writeJson(exchange, 404, "{\"error\":\"Not found\"}");
        } catch (NumberFormatException e) {
            writeJson(exchange, 400, "{\"error\":\"Invalid numeric call parameter\"}");
        } catch (IllegalArgumentException e) {
            writeJson(exchange, 400, "{\"error\":\"" + escape(e.getMessage()) + "\"}");
        } catch (SQLException e) {
            writeJson(exchange, 500, "{\"error\":\"Database error\"}");
        } finally {
            exchange.close();
        }
    }

    public synchronized void start() {
        if (closed || started) throw new IllegalStateException("Server already started or closed");
        try {
            String configured = System.getenv("WS_PORT");
            if (configured == null || configured.isBlank()) configured = System.getProperty("tlschat.wsPort", "");
            Integer wsPort = explicitWebsocketPort != null ? explicitWebsocketPort
                    : configured.isBlank() ? null : Integer.valueOf(configured);
            if (wsPort != null) {
                webSocketServer = new ChatWebSocketServer(new InetSocketAddress(
                        bindHost == null ? "0.0.0.0" : bindHost, wsPort), repository, webSocketTickets,
                        this::triggerGemini);
                webSocketServer.startAndAwait();
            }
            server.start();
            started = true;
            scheduledCallDispatcher.scheduleWithFixedDelay(this::dispatchDueScheduledCalls, 5, 15, TimeUnit.SECONDS);
        } catch (RuntimeException e) {
            close();
            throw e;
        }
    }

    int websocketPort() {
        return webSocketServer == null ? -1 : webSocketServer.getPort();
    }

    private void dispatchDueScheduledCalls() {
        try {
            for (ChatRepository.ScheduledCall call : repository.claimDueScheduledCalls(Instant.now())) {
                String title = "Запланированный звонок готов";
                String body = ("video".equals(call.mediaType()) ? "Видео" : "Аудио")
                        + " звонок по расписанию. Откройте личный чат и начните звонок.";
                ChatRepository.Notification creator = repository.createNotification(
                        call.creator(), title, body, "info", "system", null);
                ChatRepository.Notification callee = repository.createNotification(
                        call.callee(), title, body, "info", "system", null);
                if (webSocketServer != null) {
                    webSocketServer.broadcastNotification(creator);
                    webSocketServer.broadcastNotification(callee);
                }
            }
        } catch (SQLException ignored) {
            // The next scheduled pass retries other pending calls; HTTP/API traffic remains available.
        }
    }

    public int port() {
        return server.getAddress().getPort();
    }

    private void handleRegistration(HttpExchange exchange) throws IOException {
        try {
            if (!"POST".equals(exchange.getRequestMethod())) {
                writeJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            ChatRepository.Registration registration = repository.registerApplication(
                    jsonValue(body, "fullName"), jsonValue(body, "profession"),
                    jsonValue(body, "workplace"), jsonValue(body, "region"),
                    jsonValue(body, "phone"));
            writeJson(exchange, 201, registrationJson(registration));
        } catch (IllegalArgumentException e) {
            writeJson(exchange, 400, "{\"error\":\"" + escape(e.getMessage()) + "\"}");
        } catch (SQLException e) {
            writeJson(exchange, 500, "{\"error\":\"Database error\"}");
        } finally {
            exchange.close();
        }
    }

    private void handleRegistrar(HttpExchange exchange) throws IOException {
        try {
            String path = exchange.getRequestURI().getPath();
            if ("/api/registrar/login".equals(path) && "POST".equals(exchange.getRequestMethod())) {
                String configuredUsername = System.getenv("REGISTRAR_USERNAME");
                String configuredPassword = System.getenv("REGISTRAR_PASSWORD");
                if (configuredUsername == null || configuredPassword == null
                        || configuredUsername.isBlank() || configuredPassword.isBlank()) {
                    writeJson(exchange, 503, "{\"error\":\"Registrar access is not configured\"}");
                    return;
                }
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                boolean validUsername = MessageDigest.isEqual(
                        configuredUsername.trim().getBytes(StandardCharsets.UTF_8),
                        jsonValue(body, "username").trim().getBytes(StandardCharsets.UTF_8));
                boolean validPassword = MessageDigest.isEqual(
                        configuredPassword.trim().getBytes(StandardCharsets.UTF_8),
                        jsonValue(body, "password").getBytes(StandardCharsets.UTF_8));
                if (!validUsername || !validPassword) {
                    writeJson(exchange, 401, "{\"error\":\"Invalid registrar credentials\"}");
                    return;
                }
                String token = repository.createSession("REGISTRAR", "");
                setSessionCookie(exchange, token, 86400);
                writeJson(exchange, 200, "{\"token\":\"" + token + "\"}");
                return;
            }
            if (!isRegistrarAuthenticated(exchange)) {
                writeJson(exchange, 401, "{\"error\":\"Registrar authentication required\"}");
                return;
            }
            if ("/api/registrar/requests".equals(path) && "GET".equals(exchange.getRequestMethod())) {
                writeJson(exchange, 200, registrationsJson(repository.pendingRegistrations()));
                return;
            }
            String prefix = "/api/registrar/requests/";
            if (path.startsWith(prefix) && "POST".equals(exchange.getRequestMethod())) {
                String requestId = URLDecoder.decode(path.substring(prefix.length()), StandardCharsets.UTF_8);
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                ChatRepository.Registration registration = repository.decideRegistration(
                        requestId, jsonValue(body, "status"), jsonValue(body, "fullName"),
                        jsonValue(body, "profession"), jsonValue(body, "workplace"),
                        jsonValue(body, "region"), jsonValue(body, "phone"),
                        jsonValue(body, "permissions"), jsonValue(body, "username"),
                        jsonValue(body, "password"));
                if ("APPROVED".equals(registration.status())) {
                    repository.assignChatsForUser(registration.accountUsername());
                }
                writeJson(exchange, 200, registrationJson(registration));
                return;
            }

            writeJson(exchange, 404, "{\"error\":\"Not found\"}");
        } catch (IllegalArgumentException e) {
            writeJson(exchange, 400, "{\"error\":\"" + escape(e.getMessage()) + "\"}");
        } catch (SQLException e) {
            writeJson(exchange, 500, "{\"error\":\"Database error\"}");
        } finally {
            exchange.close();
        }
    }

    private void handleAdmin(HttpExchange exchange) throws IOException {
        try {
            String path = exchange.getRequestURI().getPath();
            if ("/api/admin/login".equals(path) && "POST".equals(exchange.getRequestMethod())) {
                String configuredUsername = System.getenv("ADMIN_USERNAME");
                String configuredPassword = System.getenv("ADMIN_PASSWORD");
                if (configuredUsername == null || configuredPassword == null
                        || configuredUsername.isBlank() || configuredPassword.isBlank()) {
                    writeJson(exchange, 503, "{\"error\":\"Admin access is not configured\"}");
                    return;
                }
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                boolean validUsername = MessageDigest.isEqual(
                        configuredUsername.getBytes(StandardCharsets.UTF_8),
                        jsonValue(body, "username").getBytes(StandardCharsets.UTF_8));
                boolean validPassword = MessageDigest.isEqual(
                        configuredPassword.trim().getBytes(StandardCharsets.UTF_8),
                        jsonValue(body, "password").getBytes(StandardCharsets.UTF_8));
                if (!validUsername || !validPassword) {
                    writeJson(exchange, 401, "{\"error\":\"Invalid admin credentials\"}");
                    return;
                }
                    String token = repository.createSession("ADMIN", "");
                setSessionCookie(exchange, token, 86400);
                writeJson(exchange, 200, "{\"token\":\"" + token + "\"}");
                return;
            }
            if (!isAdminAuthenticated(exchange)) {
                writeJson(exchange, 401, "{\"error\":\"Admin authentication required\"}");
                return;
            }
            if ("/api/admin/chats".equals(path) && "GET".equals(exchange.getRequestMethod())) {
                writeJson(exchange, 200, adminChatsJson(repository.adminChats()));
                return;
            }
            if ("/api/admin/chats".equals(path) && "POST".equals(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String regionRule = "";
                try {
                    regionRule = jsonValue(body, "regionRule");
                } catch (IllegalArgumentException ignored) {
                }
                ChatRepository.ChatDefinition chat = repository.createChat(
                        jsonValue(body, "id"), jsonValue(body, "type"), jsonValue(body, "name"),
                        jsonValue(body, "color"), jsonValue(body, "professionRule"),
                        jsonValue(body, "workplaceRule"), regionRule, jsonValue(body, "writePermissions"));
                writeJson(exchange, 201, chatJson(chat));
                return;
            }
            String membersPrefix = "/api/admin/chats/";
            if (path.startsWith(membersPrefix) && path.endsWith("/members")) {
                String chatId = URLDecoder.decode(path.substring(membersPrefix.length(), path.length() - "/members".length()), StandardCharsets.UTF_8);
                if ("GET".equals(exchange.getRequestMethod())) {
                    writeJson(exchange, 200, stringsJson(repository.adminChatMembers(chatId)));
                    return;
                }
                if ("POST".equals(exchange.getRequestMethod())) {
                    String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    boolean add = !"remove".equalsIgnoreCase(optionalJsonValue(body, "action", "add"));
                    repository.setChatMember(chatId, jsonValue(body, "username"), add);
                    writeJson(exchange, 200, stringsJson(repository.adminChatMembers(chatId)));
                    return;
                }
                writeJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
                return;
            }
            if ("/api/admin/users".equals(path) && "GET".equals(exchange.getRequestMethod())) {
                writeJson(exchange, 200, adminUsersJson(repository.adminUsers()));
                return;
            }
            if ("/api/admin/registrations".equals(path) && "GET".equals(exchange.getRequestMethod())) {
                writeJson(exchange, 200, registrationsJson(repository.pendingRegistrations()));
                return;
            }
            String registrationsPrefix = "/api/admin/registrations/";
            if (path.startsWith(registrationsPrefix) && "POST".equals(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                ChatRepository.Registration registration = repository.decideRegistration(
                        URLDecoder.decode(path.substring(registrationsPrefix.length()), StandardCharsets.UTF_8),
                        jsonValue(body, "status"), optionalJsonValue(body, "fullName", null),
                        optionalJsonValue(body, "profession", null), optionalJsonValue(body, "workplace", null),
                        optionalJsonValue(body, "region", null), optionalJsonValue(body, "phone", null),
                        optionalJsonValue(body, "permissions", ""), optionalJsonValue(body, "username", null),
                        optionalJsonValue(body, "password", null));
                if ("APPROVED".equals(registration.status())) {
                    repository.assignChatsForUser(registration.accountUsername());
                }
                writeJson(exchange, 200, registrationJson(registration));
                return;
            }
            String usersPrefix = "/api/admin/users/";
            if (path.startsWith(usersPrefix) && "POST".equals(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String username = URLDecoder.decode(path.substring(usersPrefix.length()), StandardCharsets.UTF_8);
                ChatRepository.AdminUser user = repository.updateUserAccess(username,
                        jsonValue(body, "status"), jsonValue(body, "permissions"),
                        optionalJsonValue(body, "temporaryPassword", ""));
                writeJson(exchange, 200, adminUserJson(user));
                return;
            }
            if ("/api/admin/notifications".equals(path) && "POST".equals(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String recipient = optionalJsonValue(body, "recipient", "");
                String expiresAtValue = optionalJsonValue(body, "expiresAt", "");
                Instant expiresAt = expiresAtValue.isBlank() ? null : Instant.parse(expiresAtValue);
                ChatRepository.Notification notification = repository.createNotification(
                        recipient, jsonValue(body, "title"), jsonValue(body, "body"),
                        jsonValue(body, "severity"), "admin", expiresAt);
                writeJson(exchange, 201, notificationJson(notification));
                if (webSocketServer != null) {
                    webSocketServer.broadcastNotification(notification);
                }
                return;
            }
            if ("/api/admin/github/commits".equals(path) && "GET".equals(exchange.getRequestMethod())) {
                if (!githubService.configured()) {
                    writeJson(exchange, 503, "{\"error\":\"GitHub integration is not configured\"}");
                    return;
                }
                writeJson(exchange, 200, githubService.commits());
                return;
            }
            String githubCommentPrefix = "/api/admin/github/commits/";
            if (path.startsWith(githubCommentPrefix) && !path.endsWith("/comments")
                    && "GET".equals(exchange.getRequestMethod())) {
                if (!githubService.configured()) {
                    writeJson(exchange, 503, "{\"error\":\"GitHub integration is not configured\"}");
                    return;
                }
                String sha = URLDecoder.decode(path.substring(githubCommentPrefix.length()), StandardCharsets.UTF_8);
                writeJson(exchange, 200, githubService.commit(sha));
                return;
            }
            if (path.startsWith(githubCommentPrefix) && path.endsWith("/comments")
                    && "POST".equals(exchange.getRequestMethod())) {
                if (!githubService.configured()) {
                    writeJson(exchange, 503, "{\"error\":\"GitHub integration is not configured\"}");
                    return;
                }
                String sha = URLDecoder.decode(path.substring(githubCommentPrefix.length(), path.length() - "/comments".length()), StandardCharsets.UTF_8);
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                writeJson(exchange, 201, githubService.comment(sha, jsonValue(body, "body")));
                return;
            }
            writeJson(exchange, 404, "{\"error\":\"Not found\"}");
        } catch (IllegalArgumentException e) {
            writeJson(exchange, 400, "{\"error\":\"" + escape(e.getMessage()) + "\"}");
        } catch (SQLException e) {
            writeJson(exchange, 500, "{\"error\":\"Database error\"}");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            writeJson(exchange, 502, "{\"error\":\"GitHub request was interrupted\"}");
        } finally {
            exchange.close();
        }
    }

    private boolean isAdminAuthenticated(HttpExchange exchange) throws SQLException {
        String token = sessionToken(exchange);
        if (token == null) return false;
        ChatRepository.Session session = repository.findSession(token);
        return session != null && "ADMIN".equals(session.role());
    }

    private boolean isRegistrarAuthenticated(HttpExchange exchange) throws SQLException {
        String token = sessionToken(exchange);
        if (token == null) return false;
        ChatRepository.Session session = repository.findSession(token);
        return session != null && "REGISTRAR".equals(session.role());
    }

    private static String sessionToken(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            String token = header.substring("Bearer ".length()).trim();
            if (!token.isBlank()) return token;
        }
        String cookies = exchange.getRequestHeaders().getFirst("Cookie");
        if (cookies == null) return null;
        for (String cookie : cookies.split(";")) {
            String[] pair = cookie.trim().split("=", 2);
            if (pair.length == 2 && "tlsChatSession".equals(pair[0]) && !pair[1].isBlank()) {
                return pair[1];
            }
        }
        return null;
    }

    private static void setSessionCookie(HttpExchange exchange, String token, int maxAgeSeconds) {
        String forwardedProto = exchange.getRequestHeaders().getFirst("X-Forwarded-Proto");
        String secure = "https".equalsIgnoreCase(forwardedProto) || exchange instanceof HttpsExchange
                ? "; Secure" : "";
        exchange.getResponseHeaders().set("Set-Cookie",
                "tlsChatSession=" + token + "; Max-Age=" + maxAgeSeconds
                        + "; Path=/; HttpOnly; SameSite=Strict" + secure);
    }

    private static void clearSessionCookie(HttpExchange exchange) {
        exchange.getResponseHeaders().add("Set-Cookie",
                "tlsChatSession=; Max-Age=0; Path=/; HttpOnly; SameSite=Strict");
    }

    private void handleChats(HttpExchange exchange) throws IOException {
        try {
            ChatRepository.UserAccount account = authenticatedUser(exchange);
            if (account == null) {
                writeJson(exchange, 401, "{\"error\":\"Login required\"}");
                return;
            }
            String path = exchange.getRequestURI().getPath();
            String[] parts = path.split("/");
            if ("POST".equals(exchange.getRequestMethod()) && "/api/chats/direct".equals(path)) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                ChatRepository.ChatDefinition chat = repository.ensureDirectChat(
                        account, jsonValue(body, "username"));
                writeJson(exchange, 201, chatJson(chat));
            } else if ("GET".equals(exchange.getRequestMethod()) && "/api/chats".equals(path)) {
                writeJson(exchange, 200, chatsJson(repository.findChatsForUser(account)));
            } else if ("GET".equals(exchange.getRequestMethod()) && parts.length == 5 && "members".equals(parts[4])) {
                writeJson(exchange, 200, stringsJson(repository.findChatMembers(parts[3], account.username())));
            } else if ("GET".equals(exchange.getRequestMethod()) && parts.length == 5 && "peer".equals(parts[4])) {
                String peer = repository.findChatPeer(parts[3], account.username());
                writeJson(exchange, 200, "{\"username\":\"" + escape(peer) + "\"}");
            } else if ("GET".equals(exchange.getRequestMethod()) && parts.length == 4 && !parts[3].isBlank()) {
                writeJson(exchange, 200, messagesJson(repository.findMessages(parts[3], account.username())));
            } else if ("POST".equals(exchange.getRequestMethod()) && parts.length == 5 && "messages".equals(parts[4])) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String text = jsonValue(body, "text");
                String chatId = parts[3];
                Message message = repository.addMessage(chatId, account.username(), account.permissions(), text);
                writeJson(exchange, 201, messageJson(message));
                broadcastMessage(chatId, message);
                if (GeminiChatAssistant.isAutomaticSupport(chatId)) {
                    ChatRepository.ChatDefinition created = repository.assistantCreateDirectChat(account, text);
                    if (created != null) {
                        broadcastMessage(chatId, repository.addAssistantMessage(chatId,
                                "Личный чат создан: " + created.name()));
                        return;
                    }
                }
                if ("marsel-cat".equals(chatId)) {
                    String meow = MarselBot.reply(Path.of("photos", "marsel"));
                    broadcastMessage("marsel-cat", repository.addMessage("marsel-cat", "Марсель 🐾", "", meow));
                } else if ("helpdesk".equals(chatId) && !account.permissions().contains("support_agent")) {
                    HelpdeskBot.Reply reply = HelpdeskBot.answer(account.displayName(), text);
                    broadcastMessage("helpdesk", repository.addMessage("helpdesk", "AI Helpdesk Bot", "",
                            reply.text() + " Категория: " + reply.category() + (reply.urgent() ? " [СРОЧНО]" : "")));
                }
                triggerGemini(chatId, text);
                return;
            } else {
                writeJson(exchange, 404, "{\"error\":\"Not found\"}");
            }
        } catch (IllegalArgumentException e) {
            writeJson(exchange, 400, "{\"error\":\"" + escape(e.getMessage()) + "\"}");
        } catch (SQLException e) {
            writeJson(exchange, 500, "{\"error\":\"Database error\"}");
        } finally {
            exchange.close();
        }
    }

    private void answerWithGemini(String chatId, String prompt) {
        if ("anonymous".equals(chatId)) return;
        try {
            ChatRepository.ChatDefinition chat = repository.findChatDefinition(chatId);
            if (chat == null) return;
            StringBuilder conversation = new StringBuilder();
            for (Message message : repository.findMessagesForAssistant(chatId, 40)) {
                conversation.append(message.senderName()).append(": ")
                        .append(message.text()).append('\n');
            }
            StringBuilder files = new StringBuilder();
            for (ChatRepository.Attachment file : repository.assistantAttachments(chatId)) {
                files.append("- ").append(file.originalName()).append(" (")
                        .append(file.contentType()).append(", ").append(file.size()).append(" bytes)");
                if (file.contentType().startsWith("text/") || file.contentType().contains("json")
                        || file.contentType().contains("xml") || file.contentType().contains("javascript")) {
                    try {
                        byte[] data = attachmentStorage.get(file.storedName());
                        files.append("\nСодержимое:\n")
                                .append(new String(data, 0, Math.min(data.length, 12000), StandardCharsets.UTF_8));
                    } catch (IOException ignored) {
                        files.append(" (содержимое временно недоступно)");
                    }
                }
                files.append('\n');
            }
            if ("executive-support".equals(chatId)) {
                files.append("\nСводка одобренных сотрудников (без паролей и токенов):\n")
                        .append(repository.assistantDirectory());
            }
            String answer = GeminiChatAssistant.answer(chatId, chat.name(), prompt,
                    conversation.toString(), files.toString());
            broadcastMessage(chatId, repository.addAssistantMessage(chatId, answer));
        } catch (Exception e) {
            System.err.println("Gemini assistant error for chat " + chatId + ": " + e.getMessage());
            try {
                broadcastMessage(chatId, repository.addAssistantMessage(chatId,
                        GeminiChatAssistant.failureMessage(e)));
            } catch (SQLException | IllegalArgumentException failure) {
                System.err.println("Could not save AI error: " + failure.getClass().getSimpleName());
            }
        }
    }

    private void triggerGemini(String chatId, String text) {
        if (!GeminiChatAssistant.shouldTrigger(chatId, text)) return;
        String prompt = GeminiChatAssistant.isAutomaticSupport(chatId)
                ? text.trim() : text.replace("!!!", "").trim();
        if (!prompt.isBlank()) httpWorkers.submit(() -> answerWithGemini(chatId, prompt));
    }

    private void broadcastMessage(String chatId, Message message) {
        if (webSocketServer != null) {
            webSocketServer.broadcast(chatId, message);
        }
    }

    private void handleUsers(HttpExchange exchange) throws IOException {
        try {
            ChatRepository.UserAccount account = authenticatedUser(exchange);
            if (account == null) {
                writeJson(exchange, 401, "{\"error\":\"Login required\"}");
                return;
            }
            if (!"GET".equals(exchange.getRequestMethod())) {
                writeJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
                return;
            }
            writeJson(exchange, 200, usersJson(repository.approvedUsers(), hasPermission(account, "hidden_data")));
        } catch (IllegalArgumentException e) {
            writeJson(exchange, 400, "{\"error\":\"" + escape(e.getMessage()) + "\"}");
        } catch (SQLException e) {
            writeJson(exchange, 500, "{\"error\":\"Database error\"}");
        } finally {
            exchange.close();
        }
    }

    private static boolean hasPermission(ChatRepository.UserAccount user, String permission) {
        return user != null && List.of(user.permissions().split(",")).contains(permission);
    }

    private void handlePage(HttpExchange exchange) throws IOException {
        String requestPath = exchange.getRequestURI().getPath();
        boolean knownPage = "/".equals(requestPath) || "/admin".equals(requestPath) || "/corporate".equals(requestPath)
                || "/manifest.webmanifest".equals(requestPath) || "/sw.js".equals(requestPath)
                || "/icons/tls-chat.svg".equals(requestPath);
        if (!"GET".equals(exchange.getRequestMethod()) || !knownPage) {
            writeJson(exchange, 404, "{\"error\":\"Not found\"}");
            exchange.close();
            return;
        }
        byte[] content;
        String resourceName = "/admin".equals(requestPath) ? "admin.html"
                : "/corporate".equals(requestPath) ? "corporate.html"
                : "/manifest.webmanifest".equals(requestPath) ? "manifest.webmanifest"
                : "/sw.js".equals(requestPath) ? "sw.js"
                : "/icons/tls-chat.svg".equals(requestPath) ? "icons/tls-chat.svg" : "index.html";
        String resource = "/web/" + resourceName;
        try (InputStream page = ChatServer.class.getResourceAsStream(resource)) {
            if (page == null) {
                writeJson(exchange, 500, "{\"error\":\"Web interface is unavailable\"}");
                exchange.close();
                return;
            }
            content = page.readAllBytes();
        }
        String contentType = resourceName.endsWith(".webmanifest") ? "application/manifest+json"
                : resourceName.endsWith(".js") ? "application/javascript; charset=UTF-8"
                : resourceName.endsWith(".svg") ? "image/svg+xml"
                : "text/html; charset=UTF-8";
        exchange.getResponseHeaders().set("Content-Type", contentType);
        securityHeaders(exchange);
        exchange.sendResponseHeaders(200, content.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(content);
        }
    }

    private void handlePhotos(HttpExchange exchange) throws IOException {
        try {
            ChatRepository.UserAccount account;
            try {
                account = authenticatedUser(exchange);
            } catch (SQLException e) {
                writeJson(exchange, 500, "{\"error\":\"Database error\"}");
                return;
            }
            if (account == null) {
                writeJson(exchange, 401, "{\"error\":\"Login required\"}");
                return;
            }
            if (!"GET".equals(exchange.getRequestMethod())) {
                writeJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
                return;
            }
            String rawPath = URLDecoder.decode(exchange.getRequestURI().getPath(), StandardCharsets.UTF_8);
            Path filePath = Path.of(rawPath.replaceFirst("^/", "")).normalize();
            if (!filePath.startsWith("photos") || !Files.exists(filePath) || Files.isDirectory(filePath)) {
                writeJson(exchange, 404, "{\"error\":\"Photo not found\"}");
                return;
            }
            String fileName = filePath.getFileName().toString().toLowerCase(Locale.ROOT);
            String mime = fileName.endsWith(".png") ? "image/png"
                    : fileName.endsWith(".gif") ? "image/gif"
                    : fileName.endsWith(".webp") ? "image/webp" : "image/jpeg";
            byte[] bytes = Files.readAllBytes(filePath);
            exchange.getResponseHeaders().set("Content-Type", mime);
            exchange.getResponseHeaders().set("Cache-Control", "public, max-age=3600");
            securityHeaders(exchange);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        } finally {
            exchange.close();
        }
    }

    private static String chatsJson(List<ChatRepository.ChatSummary> chats) {
        return "[" + chats.stream().map(chat -> "{\"id\":\"" + escape(chat.id()) + "\",\"type\":\"" +
                escape(chat.type()) + "\",\"name\":\"" + escape(chat.name()) + "\",\"color\":\"" +
                escape(chat.color()) + "\",\"members\":" + chat.members() + ",\"online\":" +
                chat.online() + ",\"unread\":0,\"pinned\":" + ("general".equals(chat.id()) || "leaders".equals(chat.id()) || "gamedev-all".equals(chat.id())) +
                ",\"canWrite\":" + chat.canWrite() +
                "}").collect(java.util.stream.Collectors.joining(",")) + "]";
    }

    private static String messagesJson(List<Message> messages) {
        return "[" + messages.stream().map(ChatServer::messageJson).collect(java.util.stream.Collectors.joining(",")) + "]";
    }

    private static String messageJson(Message message) {
        String seenByArray = message.seenBy() == null ? "[]" :
                "[" + message.seenBy().stream().map(s -> "\"" + escape(s) + "\"").collect(Collectors.joining(",")) + "]";
        return "{\"id\":" + message.id() +
                ",\"from\":\"" + escape(message.sender()) +
                "\",\"name\":\"" + escape(message.senderName()) +
                "\",\"role\":\"" + escape(message.senderRole()) +
                "\",\"text\":\"" + escape(message.text()) +
                "\",\"t\":\"" + message.sentAt().toString() +
                "\",\"out\":false" +
                ",\"seenBy\":" + seenByArray + "}";
    }

    private static String registrationJson(ChatRepository.Registration registration) {
        return "{\"id\":\"" + escape(registration.id()) + "\",\"fullName\":\"" +
                escape(registration.fullName()) + "\",\"profession\":\"" +
                escape(registration.profession()) + "\",\"workplace\":\"" +
                escape(registration.workplace()) + "\",\"region\":\"" +
                escape(registration.region()) + "\",\"phone\":\"" + escape(registration.phone()) +
                "\",\"permissions\":\"" + escape(registration.permissions()) + "\",\"status\":\"" +
                registration.status() + "\",\"accountUsername\":\"" +
                escape(registration.accountUsername()) +
                "\",\"createdAt\":\"" + registration.createdAt() + "\"}";
    }

    private static String registrationsJson(List<ChatRepository.Registration> registrations) {
        return "[" + registrations.stream().map(ChatServer::registrationJson)
                .collect(java.util.stream.Collectors.joining(",")) + "]";
    }

    private static String chatJson(ChatRepository.ChatDefinition chat) {
        return "{\"id\":\"" + escape(chat.id()) + "\",\"type\":\"" + escape(chat.type()) +
                "\",\"name\":\"" + escape(chat.name()) + "\",\"color\":\"" + escape(chat.color()) +
                "\",\"professionRule\":\"" + escape(chat.professionRule()) + "\",\"workplaceRule\":\"" +
                escape(chat.workplaceRule()) + "\",\"regionRule\":\"" + escape(chat.regionRule()) +
                "\",\"writePermissions\":\"" + escape(chat.writePermissions()) + "\"}";
    }

    private static String adminChatsJson(List<ChatRepository.ChatDefinition> chats) {
        return "[" + chats.stream().map(ChatServer::chatJson)
                .collect(java.util.stream.Collectors.joining(",")) + "]";
    }

    private static String usersJson(List<ChatRepository.UserAccount> users, boolean includeHiddenData) {
        return "[" + users.stream().map(user -> "{\"username\":\"" + escape(user.username()) +
                "\",\"displayName\":\"" + escape(user.displayName()) + "\",\"profession\":\"" +
                escape(user.profession()) + "\",\"workplace\":\"" + escape(user.workplace()) +
                "\",\"region\":\"" + escape(user.region()) +
                (includeHiddenData ? ",\"phone\":\"" + escape(user.phone()) + "\"" : "") + "}")
                .collect(java.util.stream.Collectors.joining(",")) + "]";
    }

    private static String attachmentJson(ChatRepository.Attachment attachment) {
        return "{\"id\":\"" + escape(attachment.id()) + "\",\"name\":\""
                + escape(attachment.originalName()) + "\",\"contentType\":\""
                + escape(attachment.contentType()) + "\",\"size\":" + attachment.size()
                + ",\"url\":\"/api/files/" + escape(attachment.id()) + "\"}";
    }

    private static String iceServersJson() {
        String turnUrls = System.getenv().getOrDefault("TURN_URL", "").trim();
        String turnUsername = System.getenv().getOrDefault("TURN_USERNAME", "").trim();
        String turnCredential = System.getenv().getOrDefault("TURN_CREDENTIAL", "").trim();
        StringBuilder json = new StringBuilder("{\"iceServers\":[{\"urls\":\"stun:stun.l.google.com:19302\"}");
        if (!turnUrls.isBlank() && !turnUsername.isBlank() && !turnCredential.isBlank()) {
            json.append(",{\"urls\":[");
            String[] urls = turnUrls.split(",");
            for (int i = 0; i < urls.length; i++) {
                if (i > 0) json.append(',');
                json.append('\"').append(escape(urls[i].trim())).append('\"');
            }
            json.append("],\"username\":\"").append(escape(turnUsername))
                    .append("\",\"credential\":\"").append(escape(turnCredential)).append("\"}");
        }
        return json.append("]}").toString();
    }

    private static String callJson(ChatRepository.Call call) {
        return "{\"id\":\"" + escape(call.id()) + "\",\"chatId\":\"" + escape(call.chatId())
                + "\",\"caller\":\"" + escape(call.caller()) + "\",\"callee\":\""
                + escape(call.callee()) + "\",\"mediaType\":\"" + escape(call.mediaType())
                + "\",\"status\":\"" + escape(call.status()) + "\",\"createdAt\":\""
                + call.createdAt() + "\"}";
    }

    private static String callEventJson(ChatRepository.CallEvent event) {
        return "{\"id\":" + event.id() + ",\"callId\":\"" + escape(event.callId())
                + "\",\"sender\":\"" + escape(event.sender()) + "\",\"type\":\""
                + escape(event.eventType()) + "\",\"payload\":\"" + escape(event.payload())
                + "\",\"createdAt\":\"" + event.createdAt() + "\"}";
    }

    private static String callEventsJson(List<ChatRepository.CallEvent> events) {
        return "[" + events.stream().map(ChatServer::callEventJson)
                .collect(Collectors.joining(",")) + "]";
    }

    private static String callsJson(List<ChatRepository.Call> calls) {
        return "[" + calls.stream().map(ChatServer::callJson)
                .collect(Collectors.joining(",")) + "]";
    }

    private static String scheduledCallJson(ChatRepository.ScheduledCall call) {
        return "{\"id\":\"" + escape(call.id()) + "\",\"chatId\":\"" + escape(call.chatId())
                + "\",\"creator\":\"" + escape(call.creator()) + "\",\"callee\":\""
                + escape(call.callee()) + "\",\"mediaType\":\"" + escape(call.mediaType())
                + "\",\"scheduledAt\":\"" + call.scheduledAt() + "\",\"status\":\""
                + escape(call.status()) + "\",\"createdAt\":\"" + call.createdAt() + "\"}";
    }

    private static String scheduledCallsJson(List<ChatRepository.ScheduledCall> calls) {
        return "[" + calls.stream().map(ChatServer::scheduledCallJson)
                .collect(Collectors.joining(",")) + "]";
    }

    private static String profileJson(ChatRepository.UserProfile profile) {
        if (profile == null) return "null";
        return "{\"username\":\"" + escape(profile.username()) + "\",\"displayName\":\""
                + escape(profile.displayName()) + "\",\"profession\":\"" + escape(profile.profession())
                + "\",\"workplace\":\"" + escape(profile.workplace()) + "\",\"region\":\""
                + escape(profile.region()) + "\",\"phone\":\"" + escape(profile.phone())
                + "\",\"permissions\":\"" + escape(profile.permissions()) + "\",\"about\":\""
                + escape(profile.about()) + "\",\"presence\":\"" + escape(profile.presence())
                + "\",\"lastSeen\":" + (profile.lastSeen() == null ? "null" : "\"" + profile.lastSeen() + "\"") + "}";
    }

    private static String notificationJson(ChatRepository.Notification notification) {
        return "{\"id\":\"" + escape(notification.id()) + "\",\"recipient\":\""
                + escape(notification.recipient()) + "\",\"title\":\"" + escape(notification.title())
                + "\",\"body\":\"" + escape(notification.body()) + "\",\"severity\":\""
                + escape(notification.severity()) + "\",\"createdBy\":\"" + escape(notification.createdBy())
                + "\",\"createdAt\":\"" + notification.createdAt() + "\",\"read\":"
                + notification.read() + "}";
    }

    private static String notificationsJson(List<ChatRepository.Notification> notifications) {
        return "[" + notifications.stream().map(ChatServer::notificationJson)
                .collect(Collectors.joining(",")) + "]";
    }

    private static String adminUserJson(ChatRepository.AdminUser user) {
        return "{\"username\":\"" + escape(user.username()) + "\",\"displayName\":\""
                + escape(user.displayName()) + "\",\"profession\":\"" + escape(user.profession())
                + "\",\"workplace\":\"" + escape(user.workplace()) + "\",\"region\":\""
                + escape(user.region()) + "\",\"permissions\":\"" + escape(user.permissions())
                + "\",\"status\":\"" + escape(user.status()) + "\",\"about\":\""
                + escape(user.about()) + "\",\"presence\":\"" + escape(user.presence()) + "\"}";
    }

    private static String adminUsersJson(List<ChatRepository.AdminUser> users) {
        return "[" + users.stream().map(ChatServer::adminUserJson).collect(Collectors.joining(",")) + "]";
    }

    private static String stringsJson(List<String> values) {
        return "[" + values.stream().map(value -> "\"" + escape(value) + "\"")
                .collect(Collectors.joining(",")) + "]";
    }

    private static String queryValue(String rawQuery, String key) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return "";
        }
        for (String part : rawQuery.split("&")) {
            int separator = part.indexOf('=');
            String rawKey = separator < 0 ? part : part.substring(0, separator);
            if (key.equals(URLDecoder.decode(rawKey, StandardCharsets.UTF_8))) {
                return separator < 0 ? "" : URLDecoder.decode(part.substring(separator + 1), StandardCharsets.UTF_8);
            }
        }
        return "";
    }

    private static String safeExtension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1 || fileName.length() - dot > 12) {
            return "";
        }
        String extension = fileName.substring(dot).toLowerCase(Locale.ROOT);
        return extension.matches("\\.[a-z0-9]+") ? extension : "";
    }

    private static String jsonValue(String json, String key) {
        String marker = "\"" + key + "\"";
        int keyIndex = json.indexOf(marker);
        if (keyIndex < 0) {
            throw new IllegalArgumentException("Missing field: " + key);
        }
        int start = json.indexOf('"', json.indexOf(':', keyIndex) + 1) + 1;
        int end = start;
        while (end < json.length() && json.charAt(end) != '"') {
            if (json.charAt(end) == '\\') {
                end++;
            }
            end++;
        }
        if (start == 0 || end >= json.length()) {
            throw new IllegalArgumentException("Invalid JSON field: " + key);
        }
        return json.substring(start, end).replace("\\\"", "\"").replace("\\\\", "\\");
    }

    private static String optionalJsonValue(String json, String key, String fallback) {
        try {
            return jsonValue(json, key);
        } catch (IllegalArgumentException ignored) {
            return fallback;
        }
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", "\\r").replace("\n", "\\n");
    }

    private static void writeJson(HttpExchange exchange, int status, String body) throws IOException {
        byte[] content = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        applyConfiguredCors(exchange);
        securityHeaders(exchange);
        if (status == 204) {
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        exchange.sendResponseHeaders(status, content.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(content);
        }
    }

    private static void applyConfiguredCors(HttpExchange exchange) {
        String configuredOrigin = System.getenv("CORS_ORIGIN");
        String requestOrigin = exchange.getRequestHeaders().getFirst("Origin");
        if (configuredOrigin == null || configuredOrigin.isBlank()
                || requestOrigin == null || !configuredOrigin.trim().equals(requestOrigin)) {
            return;
        }
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", requestOrigin);
        exchange.getResponseHeaders().set("Access-Control-Allow-Credentials", "true");
        exchange.getResponseHeaders().set("Vary", "Origin");
    }

    private static void securityHeaders(HttpExchange exchange) {
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().set("X-Frame-Options", "DENY");
        exchange.getResponseHeaders().set("Referrer-Policy", "strict-origin-when-cross-origin");
        exchange.getResponseHeaders().set("Permissions-Policy", "camera=(self), microphone=(self)");
        exchange.getResponseHeaders().set("Content-Security-Policy",
                "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; "
                        + "img-src 'self' data: blob:; media-src 'self' blob:; connect-src 'self' ws: wss:; "
                        + "object-src 'none'; base-uri 'self'; frame-ancestors 'none'");
        String forwardedProto = exchange.getRequestHeaders().getFirst("X-Forwarded-Proto");
        if (exchange instanceof HttpsExchange || "https".equalsIgnoreCase(forwardedProto)) {
            exchange.getResponseHeaders().set("Strict-Transport-Security",
                    "max-age=31536000; includeSubDomains");
        }
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        scheduledCallDispatcher.shutdownNow();
        if (webSocketServer != null) {
            webSocketServer.close();
        }
        server.stop(0);
        httpWorkers.shutdownNow();
        attachmentStorage.close();
        try {
            repository.close();
        } catch (SQLException e) {
            throw new IllegalStateException("Could not close database", e);
        }
        try {
            corporateRepository.close();
        } catch (SQLException e) {
            throw new IllegalStateException("Could not close corporate database", e);
        }
    }

    public static void main(String[] args) throws Exception {
        int port = args.length > 0
                ? Integer.parseInt(args[0])
                : Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        Path database = Path.of(args.length > 1 ? args[1] : "tls-chat.db");
        ChatServer chatServer = new ChatServer(port, database);
        CountDownLatch shutdown = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                chatServer.close();
            } finally {
                shutdown.countDown();
            }
        }));
        chatServer.start();
        System.out.println("TLS Chat server started: http://localhost:" + chatServer.port());
        shutdown.await();
    }

    private record LoginThrottle(int failures, Instant blockedUntil) { }
    private record BrowserHandoff(ChatRepository.UserAccount account, Instant expiresAt) { }
}
