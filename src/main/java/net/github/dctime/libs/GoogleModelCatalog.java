package net.github.dctime.libs;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure logic behind the Google AI Studio "scan available models" button: which entries of
 * Google's ListModels response are worth probing, and how the ones that pass get ordered.
 * <p>
 * Google's ListModels response has NO free-tier flag, NO input-modality field and NO quality score
 * (fields are only name/displayName/token limits/supportedGenerationMethods/sampling defaults/
 * thinking), so "free" and "accepts images" are decided by actually probing each candidate (see
 * {@link GoogleModelScanner}); this class only pre-filters the obvious non-candidates by name and
 * defines the order.
 * <p>
 * Final order is the probe's MEASURED response time, fastest first ({@link #rankByLatency}). The
 * name-based {@link #SPEED_FIRST} order (Flash-Lite, then Flash, then Gemma, then Pro, then anything
 * else; inside a tier newer versions first, explicit versions before "-latest" aliases, stable
 * before preview/exp, smaller (active) parameter count first) only breaks ties between latencies
 * too close to tell apart from a single sample.
 * <p>
 * No Minecraft/Forge import on purpose -- exercised headless by tools/verify-google-model-catalog.
 */
public final class GoogleModelCatalog {

    private GoogleModelCatalog() {
    }

    public record Candidate(String id, String displayName) {
    }

    /** Small gray 16x16 PNG sent with every probe: a model that answers with it attached accepts
     *  image input. 16x16 rather than 1x1 in case a model rejects degenerate images. */
    public static final String PROBE_IMAGE_PNG_BASE64 =
            "iVBORw0KGgoAAAANSUhEUgAAABAAAAAQCAIAAACQkWg2AAAAFElEQVR42mNoIBEwjGoY1TB8NQAAJYSAELxv8c8AAAAASUVORK5CYII=";
    public static final String PROBE_PROMPT = "Reply with OK only.";

    /** Name fragments of model families that can't serve as a text translator at all (speech,
     *  image/video generation, embeddings, realtime/audio-only, retrieval-only) -- not worth a
     *  probe request. Everything else gets probed; the probe is the real filter. */
    private static final String[] EXCLUDED_FRAGMENTS = {
            "tts", "image", "imagen", "veo", "embedding", "embed", "aqa", "live", "audio",
            "robotics", "computer-use", "banana"
    };

    public static boolean isProbeCandidate(String modelId, List<String> supportedMethods) {
        if (!supportedMethods.contains("generateContent")) return false;
        String id = modelId.toLowerCase(Locale.ROOT);
        for (String fragment : EXCLUDED_FRAGMENTS) {
            if (id.contains(fragment)) return false;
        }
        return true;
    }

    /** Parses a ListModels JSON body into the probe candidates, unordered. Throws on a body that
     *  isn't a ListModels response at all (the caller reports that as a scan error). */
    public static List<Candidate> parseCandidates(String listModelsJson) {
        JsonObject root = JsonParser.parseString(listModelsJson).getAsJsonObject();
        List<Candidate> out = new ArrayList<>();
        if (!root.has("models") || !root.get("models").isJsonArray()) return out;
        for (JsonElement element : root.getAsJsonArray("models")) {
            if (!element.isJsonObject()) continue;
            JsonObject model = element.getAsJsonObject();
            if (!model.has("name")) continue;
            String name = model.get("name").getAsString();
            String id = name.startsWith("models/") ? name.substring("models/".length()) : name;
            List<String> methods = new ArrayList<>();
            if (model.has("supportedGenerationMethods") && model.get("supportedGenerationMethods").isJsonArray()) {
                model.getAsJsonArray("supportedGenerationMethods").forEach(m -> methods.add(m.getAsString()));
            }
            if (!isProbeCandidate(id, methods)) continue;
            String displayName = model.has("displayName") ? model.get("displayName").getAsString() : id;
            out.add(new Candidate(id, displayName));
        }
        return out;
    }

    /** Lower = earlier in the list. */
    static int tier(String modelId) {
        String id = modelId.toLowerCase(Locale.ROOT);
        if (id.contains("flash-lite")) return 0;
        if (id.contains("flash")) return 1;
        if (id.startsWith("gemma")) return 2;
        if (id.contains("pro")) return 3;
        return 4;
    }

    private static final Pattern GEMINI_VERSION = Pattern.compile("gemini-(\\d+(?:\\.\\d+)?)");
    private static final Pattern GEMMA_VERSION = Pattern.compile("gemma-(\\d+(?:\\.\\d+)?)");
    // "26b-a4b" -> active 4b (mixture-of-experts); plain "31b" -> 31b
    private static final Pattern ACTIVE_PARAMS = Pattern.compile("a(\\d+(?:\\.\\d+)?)b");
    private static final Pattern TOTAL_PARAMS = Pattern.compile("-(\\d+(?:\\.\\d+)?)b");

    /** Family version (3.8, 2.5, 4 ...), or -1 when the id carries none (e.g. "gemini-flash-latest"). */
    static double version(String modelId) {
        String id = modelId.toLowerCase(Locale.ROOT);
        Matcher m = GEMINI_VERSION.matcher(id);
        if (m.find()) return Double.parseDouble(m.group(1));
        m = GEMMA_VERSION.matcher(id);
        if (m.find()) return Double.parseDouble(m.group(1));
        return -1;
    }

    static boolean isPreview(String modelId) {
        String id = modelId.toLowerCase(Locale.ROOT);
        return id.contains("preview") || id.contains("-exp");
    }

    /** Parameter count that drives speed (active params for MoE), or MAX_VALUE when unknown. */
    static double speedParams(String modelId) {
        String id = modelId.toLowerCase(Locale.ROOT);
        Matcher m = ACTIVE_PARAMS.matcher(id);
        if (m.find()) return Double.parseDouble(m.group(1));
        m = TOTAL_PARAMS.matcher(id);
        if (m.find()) return Double.parseDouble(m.group(1));
        return Double.MAX_VALUE;
    }

    public static final Comparator<Candidate> SPEED_FIRST = Comparator
            .comparingInt((Candidate c) -> tier(c.id()))
            .thenComparing(c -> version(c.id()) < 0)                 // explicit versions before "-latest" aliases
            .thenComparing(c -> -version(c.id()))                     // newer first
            .thenComparing(c -> isPreview(c.id()))                    // stable before preview/exp
            .thenComparingDouble(c -> speedParams(c.id()))           // smaller (active) params first
            .thenComparing(Candidate::id);                            // deterministic tie-break

    public static List<Candidate> rank(List<Candidate> candidates) {
        List<Candidate> sorted = new ArrayList<>(candidates);
        sorted.sort(SPEED_FIRST);
        return sorted;
    }

    /** A probed model and how long its probe took, end to end (request sent -> full response). */
    public record Measured(Candidate candidate, long latencyMs) {
    }

    /** Latencies are compared at this precision -- the same 0.1s the config screen displays them
     *  in. One probe per model is a single noisy sample, so a few-ms difference says nothing and
     *  the name-based {@link #SPEED_FIRST} order decides those instead; and since the precision
     *  matches the display, the listed times always read fastest-to-slowest (an earlier version
     *  bucketed at 150ms and listed "1. 0.7s, 2. 0.6s", which looked plain wrong). */
    static long displayedTenths(long latencyMs) {
        return Math.round(latencyMs / 100.0);
    }

    /** Measured response time first (fastest first, at 0.1s precision), name-based speed/quota
     *  order as the tie-break. */
    public static List<Measured> rankByLatency(List<Measured> measured) {
        List<Measured> sorted = new ArrayList<>(measured);
        sorted.sort(Comparator.comparingLong((Measured m) -> displayedTenths(m.latencyMs()))
                .thenComparing(Measured::candidate, SPEED_FIRST));
        return sorted;
    }
}
