package net.github.dctime.libs;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

/**
 * Network side of the Google AI Studio "scan available models" button: ListModels, then ONE tiny
 * multimodal probe (16x16 image + "Reply with OK only.") per candidate from {@link
 * GoogleModelCatalog}. A model that answers HTTP 200 is usable on this key right now (free tier
 * included -- a model with no free quota answers 429) AND accepts image input (a text-only model
 * rejects the inline image with 400). Costs one request per candidate model; Google counts quota
 * per model, so each probed model loses one request of its own budget.
 * <p>
 * Deliberately bypasses TranslationRouter: probes must hit a SPECIFIC model, not whichever provider
 * routing would pick, and must not eat the global translation RPM budget. Probes run at most
 * {@link #PROBE_CONCURRENCY} at a time so a scan isn't a 20-request burst.
 * <p>
 * No Minecraft/Forge import (java.net.http + Gson only); callers marshal callbacks back to the
 * render thread themselves. The last successful result is kept for the session ({@link
 * #lastResult()}) so reopening the provider page keeps the scanned list.
 */
public final class GoogleModelScanner {

    private GoogleModelScanner() {
    }

    private static final String BASE = "https://generativelanguage.googleapis.com/v1beta/models";
    private static final int PROBE_CONCURRENCY = 3;
    private static final int PROBE_TIMEOUT_SECONDS = 30;

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    /** usable = answered 200 to the image probe, fastest measured response first (see
     *  {@link GoogleModelCatalog#rankByLatency}). */
    public record ScanResult(List<GoogleModelCatalog.Measured> usable, int probed, String error,
                             List<String> rejected) {
        public boolean failed() {
            return error != null;
        }
    }

    private static volatile List<GoogleModelCatalog.Measured> lastResult = List.of();
    private static final AtomicBoolean SCANNING = new AtomicBoolean(false);

    public static List<GoogleModelCatalog.Measured> lastResult() {
        return lastResult;
    }

    public static boolean isScanning() {
        return SCANNING.get();
    }

    /**
     * @param onProgress (done, total) after each probe finishes; called from HTTP worker threads.
     * @return completes normally in every case (errors are reported in {@link ScanResult#error}).
     */
    public static CompletableFuture<ScanResult> scan(String rawApiKey, BiConsumer<Integer, Integer> onProgress) {
        String apiKey = ApiKeyUtil.sanitize(rawApiKey);
        CompletableFuture<ScanResult> result = new CompletableFuture<>();
        if (!SCANNING.compareAndSet(false, true)) {
            result.complete(new ScanResult(List.of(), 0, "already scanning", List.of()));
            return result;
        }
        result.whenComplete((r, t) -> SCANNING.set(false));

        HttpRequest list = HttpRequest.newBuilder()
                .uri(URI.create(BASE + "?pageSize=1000"))
                .timeout(Duration.ofSeconds(20))
                .header("x-goog-api-key", apiKey)
                .GET().build();

        CLIENT.sendAsync(list, HttpResponse.BodyHandlers.ofString()).whenComplete((resp, throwable) -> {
            if (throwable != null) {
                result.complete(new ScanResult(List.of(), 0, "connection: " + rootMessage(throwable), List.of()));
                return;
            }
            if (resp.statusCode() != 200) {
                result.complete(new ScanResult(List.of(), 0, "HTTP " + resp.statusCode(), List.of()));
                return;
            }
            List<GoogleModelCatalog.Candidate> candidates;
            try {
                candidates = GoogleModelCatalog.parseCandidates(resp.body());
            } catch (RuntimeException e) {
                result.complete(new ScanResult(List.of(), 0, "unexpected model list response", List.of()));
                return;
            }
            probeAll(apiKey, candidates, onProgress, result);
        });
        return result;
    }

    private static void probeAll(String apiKey, List<GoogleModelCatalog.Candidate> candidates,
                                 BiConsumer<Integer, Integer> onProgress, CompletableFuture<ScanResult> result) {
        int total = candidates.size();
        if (total == 0) {
            result.complete(new ScanResult(List.of(), 0, null, List.of()));
            return;
        }
        List<GoogleModelCatalog.Measured> usable = Collections.synchronizedList(new ArrayList<>());
        List<String> rejected = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger done = new AtomicInteger();
        Semaphore slots = new Semaphore(PROBE_CONCURRENCY);
        // A dedicated thread just to pace submissions (acquire() blocks); the probes themselves are
        // async and release their slot on completion.
        Thread pacer = new Thread(() -> {
            for (GoogleModelCatalog.Candidate candidate : candidates) {
                try {
                    slots.acquire();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                probe(apiKey, candidate).whenComplete((outcome, t) -> {
                    slots.release();
                    if (outcome != null && outcome.failure() == null) {
                        usable.add(new GoogleModelCatalog.Measured(candidate, outcome.latencyMs()));
                    } else {
                        rejected.add(candidate.id() + ": " + (outcome != null ? outcome.failure() : String.valueOf(t)));
                    }
                    int finished = done.incrementAndGet();
                    onProgress.accept(finished, total);
                    if (finished == total) {
                        List<GoogleModelCatalog.Measured> ranked = GoogleModelCatalog.rankByLatency(new ArrayList<>(usable));
                        lastResult = List.copyOf(ranked);
                        result.complete(new ScanResult(ranked, total, null, List.copyOf(rejected)));
                    }
                });
            }
        }, "microdaerystranslator-model-scan");
        pacer.setDaemon(true);
        pacer.start();
    }

    /** Measured response time in ms when the model answered HTTP 200 with the probe image
     *  attached, -1 otherwise. Never completes exceptionally. Timed from just before the send to the
     *  full response body: the probe asks for a one-word reply, so this is essentially the model's
     *  latency to first output (plus any "thinking" it does), which is what dominates a short
     *  tooltip translation too. Includes this machine's network round-trip, same as real use. */
    private record ProbeOutcome(long latencyMs, String failure) {
    }

    private static CompletableFuture<ProbeOutcome> probe(String apiKey, GoogleModelCatalog.Candidate candidate) {
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder()
                    .uri(URI.create(BASE + "/" + candidate.id() + ":generateContent"))
                    .timeout(Duration.ofSeconds(PROBE_TIMEOUT_SECONDS))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("x-goog-api-key", apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(JsonUtil.getGeminiJsonBody(
                            GoogleModelCatalog.PROBE_IMAGE_PNG_BASE64, GoogleModelCatalog.PROBE_PROMPT)))
                    .build();
        } catch (RuntimeException e) { // a model id that isn't a valid URI path
            return CompletableFuture.completedFuture(new ProbeOutcome(-1, "invalid model id"));
        }
        long start = System.nanoTime();
        return CLIENT.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                .handle((resp, t) -> {
                    if (t != null) return new ProbeOutcome(-1, rootMessage(t));
                    if (resp.statusCode() != 200) return new ProbeOutcome(-1, "HTTP " + resp.statusCode());
                    return new ProbeOutcome((System.nanoTime() - start) / 1_000_000L, null);
                });
    }

    private static String rootMessage(Throwable t) {
        Throwable cause = t;
        while (cause.getCause() != null) cause = cause.getCause();
        return cause.getClass().getSimpleName();
    }
}
