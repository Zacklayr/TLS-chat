package kz.zacklayr.tlschat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/** Minimal GitHub commits/comments integration. Credentials stay server-side. */
public final class GitHubService {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final String repository;
    private final String token;
    private final String apiBase;

    public GitHubService() {
        this(System.getenv().getOrDefault("GITHUB_REPOSITORY", ""),
                System.getenv().getOrDefault("GITHUB_TOKEN", ""), "https://api.github.com");
    }

    GitHubService(String repository, String token, String apiBase) {
        this.repository = repository.trim();
        this.token = token.trim();
        this.apiBase = apiBase;
    }

    public boolean configured() {
        return repository.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+") && !token.isBlank();
    }

    public String commits() throws IOException, InterruptedException {
        return request("GET", apiBase + "/repos/" + repository + "/commits?per_page=50", null);
    }

    public String configurationJson() {
        return "{\"configured\":" + configured() + ",\"repository\":\""
                + (repository.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+") ? repository : "") + "\"}";
    }

    public String commit(String sha) throws IOException, InterruptedException {
        validateSha(sha);
        return request("GET", apiBase + "/repos/" + repository + "/commits/" + sha + "?per_page=100", null);
    }

    private static void validateSha(String sha) {
        if (sha == null || !sha.matches("[A-Fa-f0-9]{7,64}")) {
            throw new IllegalArgumentException("Invalid commit SHA");
        }
    }

    public String comment(String sha, String body) throws IOException, InterruptedException {
        validateSha(sha);
        if (body == null || body.isBlank() || body.length() > 4000) {
            throw new IllegalArgumentException("Comment must contain 1..4000 characters");
        }
        return request("POST", apiBase + "/repos/" + repository
                + "/commits/" + sha + "/comments", "{\"body\":\"" + escape(body.trim()) + "\"}");
    }

    private String request(String method, String url, String body) throws IOException, InterruptedException {
        if (!configured()) throw new IllegalStateException("GitHub integration is not configured");
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("Authorization", "Bearer " + token);
        HttpRequest request = builder.method(method, body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("GitHub API returned HTTP " + response.statusCode());
        }
        return response.body();
    }

    private static String escape(String value) {
        StringBuilder result = new StringBuilder();
        for (char c : value.toCharArray()) {
            if (c == '\\' || c == '"') result.append('\\').append(c);
            else if (c < 0x20) result.append(String.format("\\u%04x", (int) c));
            else result.append(c);
        }
        return result.toString();
    }
}
