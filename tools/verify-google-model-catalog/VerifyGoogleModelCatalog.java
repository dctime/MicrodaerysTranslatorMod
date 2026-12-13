// Regression check for net.github.dctime.libs.GoogleModelCatalog -- which Google AI Studio models
// the "scan available models" button bothers probing, and the speed/quota-first order the usable
// ones are listed in.
//
// Calls the REAL production class. The model ids below are what a real free-tier key's ListModels
// returned (2026-12), so a naming-scheme change on Google's side shows up here as a wrong order.
//
// Run (from the repo root, after `./gradlew compileJava` at least once):
//   GSON=$(find ~/.gradle -name 'gson-2.10.1.jar' | head -1)
//   MAIN_CLASSES=build/classes/java/main
//   javac -cp "$GSON:$MAIN_CLASSES" -d tools/verify-google-model-catalog tools/verify-google-model-catalog/VerifyGoogleModelCatalog.java
//   java  -cp "tools/verify-google-model-catalog:$GSON:$MAIN_CLASSES" VerifyGoogleModelCatalog
// (on Windows use ';' instead of ':' as the classpath separator)
//
// What this does NOT verify:
//  - the probes themselves (GoogleModelScanner, network): whether a model is really free/usable
//    and really image-capable is decided by Google's answer to the probe, not by anything here;
//  - that the measured latencies are meaningful: rankByLatency is checked with made-up numbers;
//    a real scan takes ONE sample per model, so real orderings can shuffle between scans;
//  - translation QUALITY -- neither the latency order nor the name-based tie-break says anything
//    about it (Google exposes no quality score);
//  - the config-screen wiring (ProviderDetailScreen), which needs a running game.

import net.github.dctime.libs.GoogleModelCatalog;
import net.github.dctime.libs.GoogleModelCatalog.Candidate;

import java.util.ArrayList;
import java.util.List;

public class VerifyGoogleModelCatalog {

    private static void assertTrue(String label, boolean cond) {
        if (!cond) throw new AssertionError("FAILED: " + label);
        System.out.println("OK: " + label);
    }

    private static String listJson(String... idsWithGenerate) {
        StringBuilder sb = new StringBuilder("{\"models\":[");
        for (int i = 0; i < idsWithGenerate.length; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"name\":\"models/").append(idsWithGenerate[i]).append("\",\"displayName\":\"")
                    .append(idsWithGenerate[i].toUpperCase()).append("\",\"supportedGenerationMethods\":[\"generateContent\",\"countTokens\"]}");
        }
        // one embedding-only model: no generateContent at all
        sb.append(",{\"name\":\"models/gemini-embedding-001\",\"supportedGenerationMethods\":[\"embedContent\"]}");
        return sb.append("]}").toString();
    }

    public static void main(String[] args) {
        String json = listJson(
                "gemini-2.5-flash-preview-tts", "gemma-4-26b-a4b-it", "gemma-4-31b-it", "gemini-flash-latest",
                "gemini-flash-lite-latest", "gemini-2.5-flash", "gemini-2.5-flash-lite", "gemini-2.5-flash-image",
                "gemini-3-flash-preview", "gemini-3.1-flash-lite-preview", "gemini-3.1-flash-lite",
                "gemini-3.1-flash-image-preview", "gemini-3.1-flash-lite-image", "gemini-3.5-flash",
                "gemini-3.5-flash-lite", "gemini-omni-1.2-flash", "gemini-3.8-flash", "gemini-3.8-flash-tts",
                "gemini-3.8-pro", "gemini-live-2.5-flash", "gemini-3.8-flash-native-audio");

        List<Candidate> candidates = GoogleModelCatalog.parseCandidates(json);
        List<String> ids = new ArrayList<>();
        candidates.forEach(c -> ids.add(c.id()));

        assertTrue("'models/' prefix stripped", ids.contains("gemma-4-26b-a4b-it"));
        assertTrue("displayName carried through", candidates.stream().anyMatch(c -> c.displayName().equals("GEMMA-4-26B-A4B-IT")));
        for (String excluded : List.of("gemini-2.5-flash-preview-tts", "gemini-2.5-flash-image", "gemini-3.1-flash-image-preview",
                "gemini-3.1-flash-lite-image", "gemini-3.8-flash-tts", "gemini-live-2.5-flash", "gemini-3.8-flash-native-audio",
                "gemini-embedding-001")) {
            assertTrue("not probed: " + excluded, !ids.contains(excluded));
        }

        List<String> ranked = new ArrayList<>();
        GoogleModelCatalog.rank(candidates).forEach(c -> ranked.add(c.id()));
        System.out.println("ranked: " + ranked);

        List<String> expected = List.of(
                // flash-lite: newest first, stable before preview, alias last
                "gemini-3.5-flash-lite", "gemini-3.1-flash-lite", "gemini-3.1-flash-lite-preview", "gemini-2.5-flash-lite",
                "gemini-flash-lite-latest",
                // flash
                "gemini-3.8-flash", "gemini-3.5-flash", "gemini-3-flash-preview", "gemini-2.5-flash",
                "gemini-flash-latest", "gemini-omni-1.2-flash",
                // gemma: smaller active params first (26B-A4B MoE before dense 31B)
                "gemma-4-26b-a4b-it", "gemma-4-31b-it",
                // pro last
                "gemini-3.8-pro");
        assertTrue("speed/quota-first order", ranked.equals(expected));

        assertTrue("unversioned omni flash sorts after versioned flash", ranked.indexOf("gemini-omni-1.2-flash") > ranked.indexOf("gemini-2.5-flash"));
        assertTrue("empty list -> no candidates", GoogleModelCatalog.parseCandidates("{}").isEmpty());

        // --- final order: measured latency first, name order only as a tie-break ---
        Candidate pro = new Candidate("gemini-3.8-pro", "Pro");
        Candidate lite = new Candidate("gemini-3.5-flash-lite", "Lite");
        Candidate gemma = new Candidate("gemma-4-31b-it", "Gemma");
        Candidate flash = new Candidate("gemini-3.8-flash", "Flash");
        List<String> byLatency = new ArrayList<>();
        GoogleModelCatalog.rankByLatency(List.of(
                new GoogleModelCatalog.Measured(lite, 2400),
                new GoogleModelCatalog.Measured(pro, 600),
                new GoogleModelCatalog.Measured(gemma, 1500),
                new GoogleModelCatalog.Measured(flash, 1510)   // within the tie window of gemma
        )).forEach(m -> byLatency.add(m.candidate().id()));
        System.out.println("by latency: " + byLatency);
        assertTrue("a clearly faster model wins even if its name ranks last (pro 0.6s first, lite 2.4s last)",
                byLatency.get(0).equals("gemini-3.8-pro") && byLatency.get(3).equals("gemini-3.5-flash-lite"));
        assertTrue("near-equal latencies (1500 vs 1510ms) fall back to the name order (flash before gemma)",
                byLatency.indexOf("gemini-3.8-flash") < byLatency.indexOf("gemma-4-31b-it"));

        // the real scan that motivated the 0.1s precision: 687ms must not be listed above 608ms
        List<String> real = new ArrayList<>();
        GoogleModelCatalog.rankByLatency(List.of(
                new GoogleModelCatalog.Measured(new Candidate("gemini-3.5-flash-lite", "a"), 687),
                new GoogleModelCatalog.Measured(new Candidate("gemini-3.1-flash-lite-preview", "b"), 608),
                new GoogleModelCatalog.Measured(new Candidate("gemini-3.1-flash-lite", "c"), 769),
                new GoogleModelCatalog.Measured(new Candidate("gemini-flash-lite-latest", "d"), 762)
        )).forEach(m -> real.add(m.candidate().id()));
        System.out.println("real scan order: " + real);
        assertTrue("listed times read fastest-to-slowest at the displayed 0.1s precision (0.6, 0.7, 0.8, 0.8)",
                real.equals(List.of("gemini-3.1-flash-lite-preview", "gemini-3.5-flash-lite",
                        "gemini-3.1-flash-lite", "gemini-flash-lite-latest")));
        System.out.println("All google-model-catalog checks passed.");
    }
}
