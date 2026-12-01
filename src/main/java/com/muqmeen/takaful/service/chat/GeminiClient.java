package com.muqmeen.takaful.service.chat;

import com.muqmeen.takaful.config.GeminiProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.util.List;

@Component
public class GeminiClient {

    private static final Logger log = LoggerFactory.getLogger(GeminiClient.class);
    private static final int MAX_ATTEMPTS = 3;
    private static final Duration RETRY_BACKOFF = Duration.ofMillis(600);

    /** Admin-assistant calls must answer while the admin is waiting, so they give up much sooner. */
    private static final Duration QUICK_READ_TIMEOUT = Duration.ofSeconds(25);
    private static final Duration ROUTER_READ_TIMEOUT = Duration.ofSeconds(12);

    private final GeminiProperties properties;
    private final RestClient restClient;
    private final RestClient quickRestClient;
    private final RestClient routerRestClient;

    public GeminiClient(GeminiProperties properties) {
        this.properties = properties;
        this.restClient = buildRestClient(properties, Duration.ofMillis(properties.getReadTimeoutMs()));
        this.quickRestClient = buildRestClient(properties, min(QUICK_READ_TIMEOUT, Duration.ofMillis(properties.getReadTimeoutMs())));
        this.routerRestClient = buildRestClient(properties, min(ROUTER_READ_TIMEOUT, Duration.ofMillis(properties.getReadTimeoutMs())));
    }

    public boolean isConfigured() {
        return properties.isConfigured();
    }

    public String generate(String systemInstruction, List<GeminiContent> conversation) {
        return call(new GeminiRequest(
                new GeminiContent("user", List.of(new GeminiPart(systemInstruction))),
                conversation
        ), restClient, MAX_ATTEMPTS);
    }

    /**
     * Like {@link #generate} but with a short timeout and at most {@code maxAttempts} tries, for
     * answers someone is actively waiting on. Callers must have a non-AI fallback.
     */
    public String generateQuick(String systemInstruction, List<GeminiContent> conversation, int maxAttempts) {
        return call(new GeminiRequest(
                new GeminiContent("user", List.of(new GeminiPart(systemInstruction))),
                conversation
        ), quickRestClient, Math.max(1, Math.min(MAX_ATTEMPTS, maxAttempts)));
    }

    /** Single fast attempt returning JSON — used to classify a question; the caller falls back to rules. */
    public String generateJsonQuick(String systemInstruction, String userPrompt) {
        return call(new GeminiRequest(
                new GeminiContent("user", List.of(new GeminiPart(systemInstruction))),
                List.of(new GeminiContent("user", List.of(new GeminiPart(userPrompt)))),
                GeminiRequest.GenerationConfig.json()
        ), routerRestClient, 1);
    }

    /** Single-turn request whose answer is a JSON document (the caller parses and validates it). */
    public String generateJson(String systemInstruction, String userPrompt) {
        return call(new GeminiRequest(
                new GeminiContent("user", List.of(new GeminiPart(systemInstruction))),
                List.of(new GeminiContent("user", List.of(new GeminiPart(userPrompt)))),
                GeminiRequest.GenerationConfig.json()
        ), restClient, MAX_ATTEMPTS);
    }

    private String call(GeminiRequest body, RestClient client, int maxAttempts) {
        if (!isConfigured()) {
            throw new GeminiException("GEMINI_API_KEY is not configured");
        }

        // The free tier intermittently returns 503 ("high demand") / 429. These are transient, so
        // retry a couple of times with a short backoff before falling back — this is what makes the
        // chatbot feel reliable instead of randomly "unavailable" during Gemini load spikes.
        RestClientException lastError = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                GeminiResponse response = client.post()
                        .uri(uriBuilder -> uriBuilder
                                .path("/{model}:generateContent")
                                .queryParam("key", properties.getApiKey())
                                .build(properties.getModel()))
                        .body(body)
                        .retrieve()
                        .body(GeminiResponse.class);

                if (response == null || response.candidates() == null || response.candidates().isEmpty()) {
                    throw new GeminiException("Gemini returned an empty response");
                }
                GeminiContent first = response.candidates().get(0).content();
                if (first == null || first.parts() == null || first.parts().isEmpty()) {
                    throw new GeminiException("Gemini returned no content parts");
                }
                String text = first.parts().get(0).text();
                if (text == null || text.isBlank()) {
                    throw new GeminiException("Gemini returned blank text");
                }
                return text.trim();
            } catch (RestClientException e) {
                lastError = e;
                if (!isTransient(e) || attempt == maxAttempts) {
                    break;
                }
                log.warn("Gemini transient error (attempt {}/{}), retrying: {}", attempt, maxAttempts, e.getMessage());
                try {
                    Thread.sleep(RETRY_BACKOFF.toMillis() * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        log.warn("Gemini API call failed: {}", lastError == null ? "unknown" : lastError.getMessage());
        throw new GeminiException("Gemini API call failed", lastError);
    }

    private static boolean isTransient(RestClientException e) {
        String msg = e.getMessage();
        return msg != null && (msg.contains("503") || msg.contains("429")
                || msg.contains("UNAVAILABLE") || msg.contains("overloaded"));
    }

    private static Duration min(Duration a, Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }

    private static RestClient buildRestClient(GeminiProperties properties, Duration readTimeout) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout((int) Duration.ofMillis(properties.getConnectTimeoutMs()).toMillis());
        factory.setReadTimeout((int) readTimeout.toMillis());
        return RestClient.builder()
                .baseUrl(properties.getBaseUrl())
                .requestFactory(factory)
                .build();
    }
}
