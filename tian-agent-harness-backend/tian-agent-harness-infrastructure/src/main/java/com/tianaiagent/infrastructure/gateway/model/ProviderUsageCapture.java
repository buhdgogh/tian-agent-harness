package com.tianaiagent.infrastructure.gateway.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Reads raw provider usage before older SDK records discard provider-specific cache fields. */
public final class ProviderUsageCapture {
    public static final String REACTOR_KEY = ProviderUsageCapture.class.getName();
    private static final ThreadLocal<ProviderUsageCapture> CURRENT = new ThreadLocal<>();
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Map<Object, Totals> requests = new LinkedHashMap<>();
    private final Consumer<Totals> observer;

    public ProviderUsageCapture(Consumer<Totals> observer) { this.observer = observer; }

    public <T> T within(Supplier<T> action) {
        var previous = CURRENT.get();
        CURRENT.set(this);
        try { return action.get(); }
        finally { if (previous == null) CURRENT.remove(); else CURRENT.set(previous); }
    }

    public synchronized Totals totals() {
        Integer input = null, output = null, cached = null;
        for (var value : requests.values()) {
            input = add(input, value.input);
            output = add(output, value.output);
            // A missing cache field in any HTTP call makes the combined rate unknown.
            if (value.cached == null) return new Totals(sum(true), sum(false), null);
            cached = add(cached, value.cached);
        }
        return new Totals(input, output, cached);
    }

    private Integer sum(boolean input) {
        Integer sum = null;
        for (var value : requests.values()) sum = add(sum, input ? value.input : value.output);
        return sum;
    }

    private synchronized void accept(Object requestId, JsonNode event) {
        JsonNode raw = event.path("usage");
        if (!raw.isObject()) raw = event.path("message").path("usage");
        if (!raw.isObject()) return;
        var old = requests.getOrDefault(requestId, new Totals(null, null, null));
        var value = parse(raw);
        var merged = new Totals(value.input == null ? old.input : value.input,
                value.output == null ? old.output : value.output, value.cached == null ? old.cached : value.cached);
        requests.put(requestId, merged);
        observer.accept(totals());
    }

    public static Totals fromUsage(Usage usage) {
        if (usage == null) return new Totals(null, null, null);
        Integer cached = null;
        try { cached = parse(JSON.valueToTree(usage.getNativeUsage())).cached; }
        catch (RuntimeException ignored) { }
        return new Totals(usage.getPromptTokens(), usage.getCompletionTokens(), cached);
    }

    static Totals parse(JsonNode usage) {
        Integer input = number(usage, "prompt_tokens", "promptTokens", "input_tokens", "inputTokens");
        Integer output = number(usage, "completion_tokens", "completionTokens", "output_tokens", "outputTokens");
        Integer cached = number(usage, "prompt_cache_hit_tokens", "cache_read_input_tokens", "cached_tokens", "cachedTokens");
        if (cached == null) for (String key : new String[]{"prompt_tokens_details", "promptTokensDetails", "input_tokens_details"}) {
            cached = number(usage.path(key), "cached_tokens", "cachedTokens");
            if (cached != null) break;
        }
        // Anthropic reports uncached input separately; cache writes are input, not cache hits.
        if (input != null && (usage.has("cache_read_input_tokens") || usage.has("cache_creation_input_tokens"))) {
            input = add(input, number(usage, "cache_read_input_tokens"));
            input = add(input, number(usage, "cache_creation_input_tokens"));
        }
        if (input != null && cached != null && cached > input) cached = null;
        return new Totals(input, output, cached);
    }

    private static Integer number(JsonNode node, String... names) {
        if (node == null) return null;
        for (String key : names) {
            JsonNode value = node.get(key);
            if (value != null && value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0) return value.intValue();
        }
        return null;
    }

    private static Integer add(Integer a, Integer b) {
        if (b == null) return a;
        if (a == null) return b;
        return Math.addExact(a, b);
    }

    public static ClientHttpRequestInterceptor restInterceptor() {
        return (request, body, execution) -> {
            var capture = CURRENT.get();
            var response = execution.execute(request, body);
            if (capture == null || response.getStatusCode().isError()) return response;
            return new ClientHttpResponse() {
                private InputStream input;
                @Override public HttpStatusCode getStatusCode() throws IOException { return response.getStatusCode(); }
                @Override public String getStatusText() throws IOException { return response.getStatusText(); }
                @Override public HttpHeaders getHeaders() { return response.getHeaders(); }
                @Override public InputStream getBody() throws IOException {
                    if (input == null) {
                        var collector = new Collector(capture, false);
                        input = new FilterInputStream(response.getBody()) {
                            @Override public int read() throws IOException {
                                int value = in.read();
                                if (value < 0) collector.finish(); else collector.feed(new byte[]{(byte) value});
                                return value;
                            }
                            @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                                int size = in.read(bytes, offset, length);
                                if (size < 0) collector.finish(); else collector.feed(bytes, offset, size);
                                return size;
                            }
                            @Override public void close() throws IOException { collector.finish(); super.close(); }
                        };
                    }
                    return input;
                }
                @Override public void close() { try { if (input != null) input.close(); } catch (IOException ignored) { } response.close(); }
            };
        };
    }

    public static ExchangeFilterFunction webFilter() {
        return (request, next) -> reactor.core.publisher.Mono.deferContextual(context -> {
            var capture = context.<ProviderUsageCapture>getOrDefault(REACTOR_KEY, CURRENT.get());
            return next.exchange(request).map(response -> {
                if (capture == null || response.statusCode().isError()) return response;
                boolean sse = response.headers().contentType().map(type -> type.isCompatibleWith(org.springframework.http.MediaType.TEXT_EVENT_STREAM)).orElse(false);
                var collector = new Collector(capture, sse);
                return response.mutate().body(body -> body.doOnNext(buffer -> {
                    byte[] bytes = new byte[buffer.readableByteCount()];
                    // Read a view; the SDK still receives the original, unconsumed buffer.
                    buffer.asByteBuffer().get(bytes);
                    collector.feed(bytes);
                }).doOnComplete(collector::finish).doFinally(signal -> collector.finish())).build();
            });
        });
    }

    private static final class Collector {
        private static final int MAX_BYTES = 16 * 1024 * 1024;
        private final ProviderUsageCapture capture;
        private final boolean sse;
        private final Object id = new Object();
        private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
        private boolean overflow;
        private boolean finished;
        Collector(ProviderUsageCapture capture, boolean sse) { this.capture = capture; this.sse = sse; }
        synchronized void feed(byte[] bytes) { feed(bytes, 0, bytes.length); }
        synchronized void feed(byte[] bytes, int offset, int length) {
            if (finished) return;
            for (int i = offset; i < offset + length; i++) {
                if (sse && bytes[i] == '\n') { decode(); pending.reset(); overflow = false; }
                else if (!overflow && pending.size() < MAX_BYTES) pending.write(bytes[i]);
                else overflow = true;
            }
        }
        synchronized void finish() { if (!finished) { decode(); pending.reset(); finished = true; } }
        private void decode() {
            if (overflow || pending.size() == 0) return;
            String text = pending.toString(StandardCharsets.UTF_8).strip();
            if (sse) { if (!text.startsWith("data:")) return; text = text.substring(5).strip(); }
            try { capture.accept(id, JSON.readTree(text)); }
            catch (Exception ignored) { /* Missing or malformed usage never breaks a model response. */ }
        }
    }

    public record Totals(Integer input, Integer output, Integer cached) {}
}
