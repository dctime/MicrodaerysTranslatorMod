package net.github.dctime.libs;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;

/**
 * Wire format for packing several texts into ONE AI request (batch translation). Free API tiers
 * cap requests per minute, not text volume, so an 8-line tooltip sent line by line used to cost 8
 * requests; batched it costs 1.
 * <p>
 * Input and output are both JSON arrays of strings: JSON escaping makes the item boundaries
 * unambiguous even when a line itself contains newlines, quotes, brackets or "1." style numbering,
 * which a plain numbered-line format could not guarantee. The format instruction is English on
 * purpose -- it's a structural instruction that sits AFTER the (native, per-language, or
 * player-overridden) translation rules from {@link PromptTemplates}, and English is the most
 * reliable common ground for format compliance across every provider/model this mod supports.
 * <p>
 * No Minecraft/Forge import on purpose (see CLAUDE.md, "Minecraft-free libs/ classes"), so
 * tools/verify-batch-format can exercise it headless. Gson is a plain library dependency.
 */
public final class BatchTranslationFormat {

    private BatchTranslationFormat() {
    }

    /** Appended after the regular translation prompt (which already ends in a "text to translate:"
     *  style line) in place of the single raw text. */
    public static String buildBatchSection(List<String> texts) {
        StringBuilder sb = new StringBuilder();
        sb.append("[BATCH] The input below is a JSON array of ").append(texts.size())
                .append(" separate texts. Translate EACH text independently, following every rule above.\n")
                .append("Reply with ONLY a JSON array of exactly ").append(texts.size())
                .append(" strings, in the same order, one translation per input text. ")
                .append("No markdown, no code fences, no keys, no numbering, no explanation. ")
                .append("If a text should not be translated, put it back unchanged.\n");
        sb.append('[');
        for (int i = 0; i < texts.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append('"').append(escapeForPrompt(texts.get(i))).append('"');
        }
        sb.append(']');
        return sb.toString();
    }

    /** Minimal JSON string escaping for text the MODEL reads. Deliberately not {@link
     *  JsonUtil#escapeJson}: that one also turns every non-ASCII char into a backslash-u escape
     *  (right for an HTTP body, which the adapters escape again anyway), which here would show the
     *  model escape sequences instead of the actual section sign / accented / CJK text it needs to
     *  read, and burn tokens doing it. */
    static String escapeForPrompt(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.toString();
    }

    /**
     * Parses the model's reply back into exactly {@code expectedCount} translations, in input
     * order. Returns null when the reply can't be trusted to line up with the inputs (not JSON,
     * wrong length, a non-string element) -- the caller then re-sends those texts one by one rather
     * than risk caching translation N under text N+1. Tolerates the usual model noise around the
     * array: code fences, a leading "Here you go:", trailing remarks.
     */
    @Nullable
    public static List<String> parseBatchResponse(@Nullable String response, int expectedCount) {
        if (response == null) return null;
        int start = response.indexOf('[');
        int end = response.lastIndexOf(']');
        if (start < 0 || end <= start) return null;
        JsonArray array;
        try {
            JsonElement parsed = JsonParser.parseString(response.substring(start, end + 1));
            if (!parsed.isJsonArray()) return null;
            array = parsed.getAsJsonArray();
        } catch (RuntimeException e) { // JsonParseException / IllegalStateException on malformed input
            return null;
        }
        if (array.size() != expectedCount) return null;
        List<String> out = new ArrayList<>(expectedCount);
        for (JsonElement element : array) {
            if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) return null;
            out.add(element.getAsString());
        }
        return out;
    }
}
