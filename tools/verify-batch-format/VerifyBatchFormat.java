// Regression check for net.github.dctime.libs.BatchTranslationFormat -- the wire format that packs
// several texts into ONE AI request (batch translation) and splits the reply back apart.
//
// Calls the REAL production class (no copy-paste) and checks the prompt's embedded array with the
// SAME Gson dependency the mod uses, so a broken escape can't hide by agreeing with itself.
//
// Run (from the repo root, after `./gradlew compileJava` at least once):
//   GSON=$(find ~/.gradle -name 'gson-2.10.1.jar' | head -1)
//   MAIN_CLASSES=build/classes/java/main
//   javac -cp "$GSON:$MAIN_CLASSES" -d tools/verify-batch-format tools/verify-batch-format/VerifyBatchFormat.java
//   java  -cp "tools/verify-batch-format:$GSON:$MAIN_CLASSES" VerifyBatchFormat
// (on Windows use ';' instead of ':' as the classpath separator)
//
// What this does NOT verify:
//  - that any real model actually follows the batch instruction -- only that a reply which does
//    (or which adds the usual fences/preamble around it) is parsed correctly, and that a reply
//    which doesn't is REJECTED (null) instead of being mis-aligned;
//  - Translator's queue/dispatch logic (PENDING, collect window, expiry, solo retry, IN_FLIGHT
//    bookkeeping): Translator has Minecraft dependencies and can't load headless;
//  - the HUD counter rendering.

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import net.github.dctime.libs.BatchTranslationFormat;

import java.util.ArrayList;
import java.util.List;

public class VerifyBatchFormat {

    private static void assertTrue(String label, boolean cond) {
        if (!cond) throw new AssertionError("FAILED: " + label);
        System.out.println("OK: " + label);
    }

    /** The prompt section ends with the JSON array of inputs; pull it out and decode it with Gson. */
    private static List<String> decodeEmbeddedArray(String section) {
        int start = section.indexOf("\n[");
        JsonArray array = JsonParser.parseString(section.substring(start + 1)).getAsJsonArray();
        List<String> out = new ArrayList<>();
        array.forEach(e -> out.add(e.getAsString()));
        return out;
    }

    public static void main(String[] args) {
        List<String> tricky = List.of(
                "Iron Ingot",
                "Say \"hello\" to the \\ backslash",
                "line one\nline two\ttabbed\rcarriage",
                "§6Gold §lBold§r and [brackets], {braces}",
                "1. numbered 2. list",
                "繁體中文 already",
                "control\u0001char"
        );

        String section = BatchTranslationFormat.buildBatchSection(tricky);
        assertTrue("embedded input array round-trips through Gson exactly", decodeEmbeddedArray(section).equals(tricky));
        assertTrue("instruction states the exact count", section.contains("exactly " + tricky.size() + " strings"));
        assertTrue("non-ASCII stays readable for the model (no backslash-u escape for § or CJK)",
                section.contains("§6Gold") && section.contains("繁體中文"));
        assertTrue("the input array comes last in the section",
                section.trim().endsWith("]"));

        // --- parsing replies ---
        assertTrue("plain array", List.of("鐵錠", "你好").equals(BatchTranslationFormat.parseBatchResponse("[\"鐵錠\", \"你好\"]", 2)));
        assertTrue("code fence + preamble + trailing remark tolerated",
                List.of("a", "b").equals(BatchTranslationFormat.parseBatchResponse(
                        "Here you go:\n```json\n[\"a\",\"b\"]\n```\nHope this helps!", 2)));
        assertTrue("escaped quotes / newlines inside elements decoded",
                List.of("說 \"嗨\"", "第一行\n第二行").equals(BatchTranslationFormat.parseBatchResponse(
                        "[\"說 \\\"嗨\\\"\", \"第一行\\n第二行\"]", 2)));
        assertTrue("element containing ']' doesn't truncate the array",
                List.of("[x]", "y").equals(BatchTranslationFormat.parseBatchResponse("[\"[x]\", \"y\"]", 2)));

        assertTrue("too few items rejected", BatchTranslationFormat.parseBatchResponse("[\"a\"]", 2) == null);
        assertTrue("too many items rejected", BatchTranslationFormat.parseBatchResponse("[\"a\",\"b\",\"c\"]", 2) == null);
        assertTrue("non-string element rejected", BatchTranslationFormat.parseBatchResponse("[\"a\", 3]", 2) == null);
        assertTrue("nested array element rejected", BatchTranslationFormat.parseBatchResponse("[\"a\", [\"b\"]]", 2) == null);
        assertTrue("object instead of array rejected", BatchTranslationFormat.parseBatchResponse("{\"0\":\"a\",\"1\":\"b\"}", 2) == null);
        assertTrue("numbered-lines reply (no JSON) rejected", BatchTranslationFormat.parseBatchResponse("1. 鐵錠\n2. 你好", 2) == null);
        assertTrue("truncated reply rejected", BatchTranslationFormat.parseBatchResponse("[\"鐵錠\", \"你", 2) == null);
        assertTrue("null reply rejected", BatchTranslationFormat.parseBatchResponse(null, 2) == null);

        System.out.println("All batch-format checks passed.");
    }
}
