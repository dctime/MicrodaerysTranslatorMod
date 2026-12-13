package net.github.dctime.libs;

import com.mojang.blaze3d.systems.RenderSystem;
import net.github.dctime.Config;
import net.github.dctime.MicrodaerysTranslatorClient;
import net.github.dctime.events.ScreenEventRender;
import net.github.dctime.libs.routing.ProviderFailureType;
import net.github.dctime.libs.routing.TranslationJob;
import net.github.dctime.libs.routing.TranslationResult;
import net.github.dctime.libs.routing.TranslationRouter;
import net.github.dctime.libs.routing.VisionRequirement;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.loading.FMLPaths;

import javax.annotation.Nullable;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static net.github.dctime.libs.ScreenShotter.getItemStackImage;

public class Translator {
    // single source of truth for "what language are we actually translating into right now" --
    // every call site (cache key, prompt, skip-detection, official-translation lookup) must go
    // through this, not read Config.TARGET_LANGUAGE.get() directly, or they can silently drift
    // out of sync with each other (same failure shape as the fixedText/originalText coupling).
    private static String resolveTargetLanguage() {
        return Config.FOLLOW_GAME_LANGUAGE.get()
                ? Minecraft.getInstance().getLanguageManager().getSelected()
                : Config.TARGET_LANGUAGE.get();
    }

    // Promoted from a private nested record to the shared net.github.dctime.libs.TranslationCacheKey
    // (mailbox review round 023/024, point R2): a Router job can span several sequential provider
    // attempts, widening the window in which Config.TARGET_LANGUAGE could change mid-flight -- job
    // identity is resolved ONCE here at request time and reused verbatim for IN_FLIGHT and the
    // eventual cache write-back, never re-resolved from live config partway through.
    private static TranslationCacheKey keyFor(String text) {
        return new TranslationCacheKey(resolveTargetLanguage(), text);
    }

    private static ConcurrentHashMap<TranslationCacheKey, String> translationCache = new ConcurrentHashMap<>();

    // set (O(1)) whenever translationCache changes; a periodic tick (see OnClientTickEvent)
    // flushes to disk only when this is true, instead of re-serializing the whole cache on every
    // single successful translation (which would cost O(cache size) per translation).
    private static volatile boolean cacheDirty = false;

    private static Path cacheFilePath() {
        return FMLPaths.CONFIGDIR.get().resolve(MicrodaerysTranslatorClient.MODID).resolve("translation_cache.json");
    }

    /** Call once at mod startup, before any translation happens. */
    public static void loadCacheFromDisk() {
        Map<String, Map<String, String>> nested = TranslationDiskCache.load(cacheFilePath());
        boolean normalized = false;
        for (Map.Entry<String, Map<String, String>> langEntry : nested.entrySet()) {
            for (Map.Entry<String, String> textEntry : langEntry.getValue().entrySet()) {
                String value = textEntry.getValue();
                // Caches written by 2.0.0 and earlier stored same-language hits verbatim
                // ("鋒利 III" -> "鋒利 III", "橡木告示牌" -> "橡木告示牌"), which renders as a
                // duplicated line. 2.0.1 stopped writing them, but the old entries on disk kept
                // being served from textInCache() before any new write could replace them.
                // Rewrite them to the "" "nothing to show" marker on load, and persist that.
                if (value != null && !value.isEmpty() && isEchoOf(textEntry.getKey(), value)) {
                    value = "";
                    normalized = true;
                }
                translationCache.put(new TranslationCacheKey(langEntry.getKey(), textEntry.getKey()), value);
            }
        }
        if (normalized) cacheDirty = true;
    }

    // Every disk write goes through this single-thread executor, never ForkJoinPool.commonPool
    // directly, so two overlapping flushes (the periodic tick's and, since clearCache() started
    // flushing on demand, an on-demand one) can never run their save() calls concurrently against
    // each other -- they queue instead. TranslationDiskCache.save() already gives each individual
    // call a uniquely-named tmp file (so a race can't corrupt the file into a mixed/invalid blob),
    // but it makes no promise about WHICH concurrent call's content ends up on disk if two run at
    // once (see its javadoc) -- this executor is what turns "call order" into "disk order" for
    // this mod's one real caller. Daemon thread: matches the previous commonPool-based behavior
    // (doesn't block JVM shutdown by itself); see flushCacheToDiskSync() for the path that
    // deliberately waits for a write to finish before returning.
    private static final ExecutorService CACHE_WRITE_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "microdaerystranslator-cache-writer");
        t.setDaemon(true);
        return t;
    });

    /** Cheap to call often (e.g. every tick): no-ops unless the cache actually changed since the last flush. */
    public static void flushCacheToDiskIfDirty() {
        if (!cacheDirty) return;
        cacheDirty = false;
        CACHE_WRITE_EXECUTOR.execute(Translator::writeCacheToDisk);
    }

    /**
     * Same as {@link #flushCacheToDiskIfDirty()}, but BLOCKS the calling thread until the write
     * has actually finished (or {@link #CACHE_WRITE_TIMEOUT_SECONDS} elapses), instead of merely
     * queuing it. Used by {@link #clearCache}: that path can be followed immediately by the player
     * quitting the game, and the periodic/logout flushes it would otherwise rely on don't fire
     * reliably from the main menu (no world tick, no logout event) -- queuing the write (as
     * flushCacheToDiskIfDirty() does) only narrows that race to milliseconds instead of closing
     * it, since the write still happens on a daemon thread the JVM can kill mid-task on exit.
     * <p>
     * Waiting here is USUALLY cheap -- not because this task's own payload is small (it is, right
     * after clear() empties the map, but that's not the point), but because {@code
     * CACHE_WRITE_EXECUTOR} is single-threaded: if a periodic flush of a large cache is already
     * running (or merely queued ahead of this call), this blocks until THAT finishes too, not just
     * its own near-instant write. Bounded by a timeout specifically so that worst case (a slow
     * disk, an antivirus lock, a network-mounted config dir) freezes the render thread for at most
     * {@link #CACHE_WRITE_TIMEOUT_SECONDS} seconds, never indefinitely -- a timeout does NOT
     * cancel the underlying task, which keeps running in the background and will still land
     * eventually.
     */
    private static final int CACHE_WRITE_TIMEOUT_SECONDS = 5;

    // E8: also called on logout (PlayerJoinWorldEvent.onClientLogout). Closing the window in a world
    // goes Minecraft.destroy() -> disconnect() (fires LoggingOut) -> close() -> System.exit(0), and
    // System.exit never waits for the daemon writer -- the async flush that used to run there could
    // be killed mid-write, losing up to 600 ticks of paid-for translations. When not dirty this
    // still waits on a no-op: the executor is FIFO, so that also waits out a periodic flush that
    // was already queued/running (it had already cleared cacheDirty).
    public static void flushCacheToDiskSync() {
        boolean dirty = cacheDirty;
        // only clear what was actually read as dirty: an unconditional "= false" could overwrite a
        // put()+cacheDirty=true that an HTTP callback made between the read and this line (R2).
        if (dirty) cacheDirty = false;
        try {
            CACHE_WRITE_EXECUTOR.submit(dirty ? Translator::writeCacheToDisk : () -> {}).get(CACHE_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cacheDirty = true; // unknown whether the write landed -- assume not, let a later flush retry
        } catch (ExecutionException e) {
            LOGGER.warn("Failed to flush translation cache to disk: " + e.getMessage());
            cacheDirty = true; // the write did not land -- don't let the caller report success while this stays false
        } catch (TimeoutException e) {
            LOGGER.warn("Translation cache write did not finish within " + CACHE_WRITE_TIMEOUT_SECONDS
                    + "s; continuing in the background instead of freezing the game.");
            cacheDirty = true; // don't know yet whether the still-running task will succeed -- a later flush retries
        }
    }

    private static void writeCacheToDisk() {
        // ConcurrentHashMap iteration is thread-safe on its own, so the O(cache size) flatten can
        // happen on the writer thread too -- the caller only pays O(1): clear the flag, hand off.
        Map<String, Map<String, String>> nested = new HashMap<>();
        for (Map.Entry<TranslationCacheKey, String> entry : translationCache.entrySet()) {
            nested.computeIfAbsent(entry.getKey().lang(), lang -> new HashMap<>()).put(entry.getKey().text(), entry.getValue());
        }
        try {
            TranslationDiskCache.save(cacheFilePath(), nested);
        } catch (IOException e) {
            LOGGER.warn("Failed to write translation cache to disk: " + e.getMessage());
            // Without this, a failed write leaves cacheDirty permanently false (both callers set
            // it false BEFORE this task runs, to avoid a re-check race), so the periodic flush
            // would never retry -- the failed write is lost until some unrelated new translation
            // happens to mark the cache dirty again. Safe to set unconditionally: if something
            // else already set it true in the meantime, this is a harmless redundant write later,
            // never a lost one.
            cacheDirty = true;
        }
    }

    // per-job in-flight tracking replaces the old single global "translating" lock, which dropped
    // every request but the first when hovering across several items in one frame. Keyed by
    // TranslationCacheKey (lang+text), not raw text (mailbox review round 023/024, point R2) -- see
    // keyFor()'s javadoc. RETRY_AFTER/RETRY_ATTEMPTS (the old text-keyed 429 backoff) and
    // CONCURRENCY_LIMIT/REQUEST_RATE_LIMITER/CLIENT (the old single global throttle/HTTP client) are
    // gone, not renamed -- replaced by per-provider ProviderRuntimeState and TranslationRouter's own
    // global safety cap/HttpClient (mailbox review round 023, point R1; see TranslationRouter's
    // class javadoc for the full replacement).
    private static final Set<TranslationCacheKey> IN_FLIGHT = ConcurrentHashMap.newKeySet();

    // A failed job's text, and when it failed. When every provider is in cooldown (or none is
    // configured) the router fails instantly, IN_FLIGHT is cleared in the same callback, and the
    // tooltip fired the same request again on the very next frame -- one [DIAG] line plus one
    // instant failure per text per frame (~680 log lines per text in 40s seen in the 2.0.0 ports).
    // Keyed per text, so this never blocks a DIFFERENT text the way the removed text-keyed 429
    // backoff did; it only spaces out retries of the one that just failed. Cleared with the cache.
    private static final Map<TranslationCacheKey, Long> RECENT_FAILURE = new ConcurrentHashMap<>();
    private static final long FAILED_TEXT_RETRY_DELAY_MILLIS = 5_000L;
    // screenshot translation is a single, unrelated flow (fixed ":" text) with its own busy flag.
    public static volatile boolean screenshotTranslating = false;

    public static boolean isTranslating() {
        return screenshotTranslating || !IN_FLIGHT.isEmpty() || getPendingCount() > 0;
    }

    /** Texts currently inside a request that has been sent (batched or not) -- the HUD's "translating" count. */
    public static int getInFlightCount() {
        return IN_FLIGHT.size();
    }

    /** Texts queued for the next batch but not sent yet -- the HUD's "pending" count. */
    public static int getPendingCount() {
        synchronized (PENDING_LOCK) {
            return PENDING.size();
        }
    }

    // ===================== Batch translation =====================
    // Free API tiers limit requests per minute, not text volume, so instead of one request per
    // tooltip line / quest paragraph / advancement title, callers only queue the text
    // (enqueuePending) and dispatchPendingTranslations() -- run once per client tick -- packs up to
    // BATCH_MAX_ITEMS of them into ONE request (wire format: BatchTranslationFormat).

    private static final class PendingText {
        final TranslationCacheKey key;
        final String text;
        final long queuedAt;
        /** Must be sent alone: a batch it was in came back malformed / misaligned, so it's retried
         *  through the plain one-text prompt instead of risking the same failure again. */
        final boolean solo;
        volatile long lastRequestedAt;

        PendingText(TranslationCacheKey key, String text, boolean solo, long now) {
            this.key = key;
            this.text = text;
            this.solo = solo;
            this.queuedAt = now;
            this.lastRequestedAt = now;
        }
    }

    private static final Object PENDING_LOCK = new Object();
    // insertion-ordered: oldest request goes out first
    private static final LinkedHashMap<TranslationCacheKey, PendingText> PENDING = new LinkedHashMap<>();

    /** Upper bound on texts per request -- keeps one malformed reply from costing too many retries. */
    private static final int BATCH_MAX_ITEMS = 20;
    /** Upper bound on source characters per request, so the reply stays well under the smallest
     *  output cap among the adapters (AnthropicAdapter's max_tokens = 1024) even for CJK targets.
     *  A single text longer than this still goes out, alone. */
    private static final int BATCH_MAX_CHARS = 1200;
    /** Wait this long after the oldest queued text before sending a not-yet-full batch: one tooltip
     *  arrives in a single frame anyway, this also lets the next few hovered items / quest
     *  paragraphs join the same request instead of each taking their own. */
    private static final long BATCH_COLLECT_WINDOW_MILLIS = 300L;
    /** Every caller re-requests its text every frame/tick while it's visible, so a queued text
     *  nobody has asked for in this long is no longer on screen -- drop it rather than spend a
     *  request on it (a brief hover while sweeping the mouse across an inventory, a closed chest). */
    private static final long PENDING_EXPIRY_MILLIS = 30_000L;
    /** After a batch the router dropped without sending anything (global peek passed, but every
     *  provider's own RPM budget/concurrency was full), wait this long before trying again --
     *  otherwise the batch bounces between the queue and the router every tick (20x/s), rebuilding
     *  the prompt and logging a [DIAG] line each time. */
    private static final long DISPATCH_BACKOFF_MILLIS = 1_000L;
    private static volatile long nextDispatchAllowedAt = 0L;

    private static void enqueuePending(TranslationCacheKey key, String text, boolean solo) {
        long now = System.currentTimeMillis();
        synchronized (PENDING_LOCK) {
            PendingText existing = PENDING.get(key);
            // a solo re-queue upgrades a plain entry; anything else just refreshes the existing one
            // (and an existing solo entry keeps its "send alone" marker)
            if (existing != null && (existing.solo || !solo)) {
                existing.lastRequestedAt = now;
                return;
            }
            PENDING.put(key, new PendingText(key, text, solo, now));
        }
    }

    /** Called once per client tick (OnClientTickEvent). Sends at most one request per call. */
    public static void dispatchPendingTranslations() {
        List<PendingText> batch = new ArrayList<>();
        long now = System.currentTimeMillis();
        synchronized (PENDING_LOCK) {
            if (PENDING.isEmpty()) return;
            String lang = resolveTargetLanguage();
            // target language switched since these were queued (their prompt would be wrong) or
            // nobody is looking at them any more -- either way not worth a request
            PENDING.values().removeIf(p -> !p.key.lang().equals(lang) || now - p.lastRequestedAt > PENDING_EXPIRY_MILLIS);
            if (PENDING.isEmpty()) return;
            // same peek the direct path uses (E3): with the RPM window full the router would only
            // drop the job, so leave everything queued until a slot frees up
            if (!TranslationRouter.hasGlobalCapacityNow()) return;
            if (now < nextDispatchAllowedAt) return;

            PendingText oldest = PENDING.values().iterator().next();
            if (PENDING.size() < BATCH_MAX_ITEMS && now - oldest.queuedAt < BATCH_COLLECT_WINDOW_MILLIS) return;

            if (oldest.solo) {
                batch.add(oldest);
            } else {
                int chars = 0;
                for (PendingText p : PENDING.values()) {
                    if (p.solo) continue;
                    if (!batch.isEmpty() && (batch.size() >= BATCH_MAX_ITEMS || chars + p.text.length() > BATCH_MAX_CHARS)) break;
                    batch.add(p);
                    chars += p.text.length();
                }
            }
            for (PendingText p : batch) {
                PENDING.remove(p.key);
                IN_FLIGHT.add(p.key);
            }
        }

        if (batch.size() == 1) {
            PendingText only = batch.get(0);
            sendSingle(only.key, only.text, null, false);
        } else {
            sendBatch(batch);
        }
    }

    private static void sendBatch(List<PendingText> batch) {
        List<String> texts = new ArrayList<>(batch.size());
        for (PendingText p : batch) texts.add(p.text);
        String prompt = resolvePrompt(false) + "\n" + BatchTranslationFormat.buildBatchSection(texts);
        // The router never reads job.key() (identity/caching stays here, per its javadoc); this is a
        // descriptive placeholder only -- each text's own key is what gets cached below.
        TranslationCacheKey jobKey = new TranslationCacheKey(batch.get(0).key.lang(), "[batch x" + batch.size() + "] " + texts.get(0));
        TranslationJob job = new TranslationJob(jobKey, prompt, null, false, VisionRequirement.NONE);
        int generation = cacheGeneration.get();

        LOGGER.info("[DIAG] batch translation request: count=" + batch.size()
                + " provider_mode=" + Config.PROVIDER_MODE.get()
                + " resolvedTargetLanguage=" + jobKey.lang());

        TranslationRouter.translate(job).whenComplete((result, throwable) -> {
            try {
                if (throwable != null) {
                    LOGGER.warn("TranslationRouter.translate completed exceptionally (this should not happen): "
                            + throwable.getMessage());
                    return;
                }
                if (!result.succeeded()) {
                    if (result.finalFailure() == null) {
                        // dropped without a single real attempt (no global/provider capacity right
                        // now) -- put them back in line and pause dispatching briefly
                        nextDispatchAllowedAt = System.currentTimeMillis() + DISPATCH_BACKOFF_MILLIS;
                        for (PendingText p : batch) enqueuePending(p.key, p.text, false);
                        return;
                    }
                    long failedAt = System.currentTimeMillis();
                    for (PendingText p : batch) RECENT_FAILURE.put(p.key, failedAt);
                    handleTranslationFailure(result.finalFailure(), false);
                    return;
                }
                if (generation != cacheGeneration.get()) {
                    LOGGER.debug("Discarding batch translation started before the cache was cleared");
                    return;
                }

                List<String> translations = BatchTranslationFormat.parseBatchResponse(result.translatedText(), batch.size());
                if (translations == null) {
                    // can't line replies up with inputs -- never guess; retry each text on its own
                    LOGGER.warn("Batch translation reply was not a JSON array of " + batch.size()
                            + " strings; retrying those texts one by one");
                    for (PendingText p : batch) enqueuePending(p.key, p.text, true);
                    return;
                }
                for (int i = 0; i < batch.size(); i++) {
                    PendingText p = batch.get(i);
                    String translated = cleanText(translations.get(i));
                    if (translated.isEmpty()) {
                        enqueuePending(p.key, p.text, true); // model skipped this one -- retry it alone
                        continue;
                    }
                    translationCache.put(p.key, isEchoOf(p.text, translated) ? "" : translated);
                }
                cacheDirty = true;
                LOGGER.debug("Batch translated " + batch.size() + " texts via " + result.providerUsed());
                resetHttpErrorFlags();
            } finally {
                // only AFTER the cache writes above: removing first would leave a frame where a
                // text is neither in flight nor cached, and the render thread would queue it again
                for (PendingText p : batch) IN_FLIGHT.remove(p.key);
            }
        });
    }
    private static boolean hasShowConnectionError = false;
    private static boolean hasShowAPIKEYError = false;
    private static boolean hasShowRequestTooFrequentError = false;
    private static boolean hasShowOtherError = false;
    // Deliberately its OWN flag, not sharing hasShowOtherError (mailbox review round 029, point
    // W1): every other flag here is reset by resetHttpErrorFlags() on the NEXT SUCCESSFUL
    // translation -- but NO_ELIGIBLE_PROVIDER is a configuration problem (every provider disabled),
    // and by definition no translation can ever succeed while it holds, so that reset event can
    // never fire. Sharing hasShowOtherError would let an earlier, unrelated transient error
    // permanently latch it (or vice versa) for the rest of the session. Reset instead by {@link
    // #resetProviderEligibilityErrorFlag()}, called when the provider pool configuration actually
    // changes (see PendingTranslatorConfig.saveToConfig()) -- the one event that can actually change
    // this condition.
    private static boolean hasShowNoEligibleProviderError = false;
    private static Logger LOGGER = LoggerFactory.getLogger(Translator.class);
    // --- ftb quest ---

    public enum KeyTriggeredSource {
        MOUSE_BUTTON_EVENT,
        CLIENT_TICK
    }

    private static boolean deletingTranslationKeyHold = false;
    private static KeyTriggeredSource deletingTranslationSource = null;

    public static boolean getDeletingTranslationKeyHold() {
        return deletingTranslationKeyHold;
    }

    public static void setDeletingTranslationKeyHold(boolean value, KeyTriggeredSource src) {
        if (!value && src != deletingTranslationSource) return; // two sources spamming false
        if (!deletingTranslationKeyHold && value) {
            Player player = Minecraft.getInstance().player;
            if (player == null) return;
            player.sendSystemMessage(Component.literal("Cleared Displayed Translations").withStyle(ChatFormatting.YELLOW));
            player.sendSystemMessage(Component.literal("重新翻譯目前顯示的翻譯").withStyle(ChatFormatting.YELLOW));
        }
        deletingTranslationSource = src;
        deletingTranslationKeyHold = value;
    }

    public static final Style translatedStyle = Style.EMPTY.withColor(ChatFormatting.GRAY);

    public static boolean textInCache(String text) {
        if (deletingTranslationKeyHold) {
            translationCache.remove(keyFor(text));
//            System.out.println("REMOVE TRANSLATION: " + text);
            return false;
        }

//        System.out.println("FINDING TRNASLATION IN CACHE: " + text + " deleting: " + deletingTranslationKeyHold);
        return translationCache.containsKey(keyFor(text));
    }

    public static String getTranslationFromCache(String text) {
        return translationCache.get(keyFor(text));
    }

    /** How many entries are currently cached, across all target languages. Cheap (O(1)): backed by ConcurrentHashMap.size(). */
    public static int getCacheSize() {
        return translationCache.size();
    }

    /**
     * Clears the cache regardless of whether a player is present (e.g. the config screen can be
     * opened from the main menu, before joining a world, or {@code DELETE_TRANSLATION_CACHE} can
     * be pressed at the title screen -- {@code KeyConflictContext.UNIVERSAL} fires everywhere).
     * {@code showMessage} only gates the chat feedback -- the clear itself, and {@code
     * cacheDirty}, are never skipped just because there's no player to message. NOTE: this is a
     * real behavior change from the old player-gated clearCache(): previously a no-player call was
     * a full no-op (cache NOT cleared); now it always clears, only the chat message is
     * conditional. Callers with no other feedback mechanism (a GUI updating its own "N entries"
     * label, for instance) should pass false and surface the result themselves.
     * <p>
     * Flushes to disk SYNCHRONOUSLY (blocks until the write finishes) rather than going through
     * the periodic tick/logout flush: neither of those fires reliably from the main menu (no world
     * tick, no logout event), and merely queuing an async write (as flushCacheToDiskIfDirty() does
     * elsewhere) leaves a real, if narrow, window where a player who quits within milliseconds of
     * clearing can still lose the clear -- the write runs on a daemon thread the JVM can kill
     * mid-task on exit. Blocking here is cheap: by this point clear() has already emptied the map,
     * so the write is a handful of bytes, not O(cache size).
     */
    // E9: bumped by every clearCache(). A job snapshots it when it starts and only writes its result
    // back if no clear happened in between -- otherwise a job still in flight when the player
    // changed the prompt and confirmed "clear cache" landed afterwards and re-inserted (and
    // flushed to disk) a translation made with the old prompt the player had just discarded.
    private static final AtomicInteger cacheGeneration = new AtomicInteger();

    public static void clearCache(boolean showMessage) {
        cacheGeneration.incrementAndGet();
        RECENT_FAILURE.clear(); // F4 / "clear cache" is also how a player asks for an immediate retry
        synchronized (PENDING_LOCK) {
            PENDING.clear(); // queued under the old prompt/settings -- callers re-queue what's still on screen
        }
        if (Translator.translationCache.isEmpty()) return;
        Translator.translationCache.clear();
        cacheDirty = true; // otherwise a quit before the flush below leaves the stale cache on disk
        flushCacheToDiskSync();
        Player player = Minecraft.getInstance().player;
        if (player != null) {
            if (showMessage) {
                player.sendSystemMessage(Component.literal("Translation cache cleared.").withStyle(ChatFormatting.YELLOW));
                player.sendSystemMessage(Component.literal("清除翻譯快取").withStyle(ChatFormatting.YELLOW));
            }
        } else if (showMessage) {
            // showMessage=true means the caller wanted chat feedback but there was no player to
            // give it to -- log is the only feedback channel left for that case. showMessage=false
            // callers (e.g. the GUI) have their own feedback (a widget label), so no log line here
            // for them -- there's nothing unusual to record.
            LOGGER.info("Translation cache cleared (no player present to notify in chat).");
        }
    }

    public static void clearCache() {
        clearCache(true);
    }

    private static String resolvePrompt(boolean isScreenShot) {
        String override = isScreenShot ? Config.PROMPT_SCREENSHOT.get() : Config.PROMPT.get();
        String targetLanguage = resolveTargetLanguage();

        // blank OR byte-identical to a default this mod shipped in some past version (NeoForge
        // never overwrites an existing config key's saved value when the code's default changes,
        // so a config generated under an older version is permanently stuck on one of those exact
        // strings otherwise -- confirmed with a real player's config, not hypothetical) -> pick
        // the built-in prompt written natively for the target language (see PromptTemplates); any
        // other non-blank value is a genuine player override, used for every language.
        boolean useBuiltInTemplate = isScreenShot
                ? PromptTemplates.isBlankOrLegacyScreenshotDefault(override)
                : PromptTemplates.isBlankOrLegacyDefault(override);
        if (useBuiltInTemplate) {
            return isScreenShot ? PromptTemplates.screenshotPromptFor(targetLanguage) : PromptTemplates.promptFor(targetLanguage);
        }

        // PROMPT/PROMPT_SCREENSHOT overrides are freely player-editable config strings, so this
        // must be a literal substitution, not String.format()/.formatted() semantics: a lone '%'
        // typed into a custom prompt (e.g. "不要翻超過 90% 的內容") would make .formatted() throw
        // IllegalFormatException, which nothing upstream catches -- a config edit that once was
        // harmless plain text would crash every tooltip render. .replace() can never throw.
        return override.replace("%s", TargetLanguage.displayName(targetLanguage));
    }

    public static void requestTranslateToTraditionalChinese(String textInEnglish) throws IOException, InterruptedException {
        requestTranslateToTraditionalChinese(textInEnglish, null, false);
    }

    /**
     * True when this tooltip line is just "which mod is this item from" (e.g. JEI's mod-name
     * line: "Minecraft", "FTB Quests"). That text is a mod's own brand name -- a proper noun the
     * AI already declines to translate per the prompt's own "don't translate mod IDs" rule -- so
     * requesting a translation for it only wastes an API call and, once the AI dutifully echoes
     * it back unchanged, appends a confusing "Minecraft Minecraft" duplicate onto the tooltip.
     * The caller should leave a matching line completely untouched: no lookup, no AI, no append.
     */
    public static boolean isModNameLine(ItemStack stack, String renderedText) {
        if (stack == null || stack.isEmpty()) return false;
        return isModNameLine(BuiltInRegistries.ITEM.getKey(stack.getItem()).getNamespace(), renderedText);
    }

    /**
     * Same check keyed by a registry namespace instead of an item -- for Jade looking at an
     * entity (or an item-less block such as a fluid), where there is no ItemStack to take the
     * namespace from and every "Minecraft" line under a mob used to go to the AI.
     * Formatting codes are stripped first: some Jade versions write the line as "§9§oMinecraft".
     */
    public static boolean isModNameLine(@Nullable String namespace, String renderedText) {
        if (namespace == null || renderedText == null || renderedText.isBlank()) return false;
        String plain = ChatFormatting.stripFormatting(renderedText);
        if (plain == null) return false;
        String text = plain.strip();
        return ModList.get().getModContainerById(namespace)
                .map(container -> container.getModInfo().getDisplayName().equals(text))
                .orElse(false);
    }

    /**
     * Called every tick (see OnClientTickEvent) while a container screen (chest, crafting table,
     * ...) is open, so items inside it are already cached by the time the player hovers them.
     * Deliberately NOT a one-shot call on screen-open: the whole IN_FLIGHT/Semaphore(4) safety
     * net only stays safe because a request that loses tryAcquire() gets retried on a LATER call
     * -- true every frame for hover (RenderTooltipEvent), but a single screen-open event never
     * fires again, so most of a large container's items would silently never get retried. Calling
     * this every tick while the screen stays open reuses that same "there will be a next attempt"
     * guarantee instead of only pretending to.
     * Tries the official-translation short-circuit first (same as tooltip line 0) before ever
     * calling the AI, so a container full of ordinary vanilla items costs zero API calls.
     */
    public static void pretranslateOpenContainerIfAny() {
        if (!(Minecraft.getInstance().screen instanceof AbstractContainerScreen<?> containerScreen)) return;
        // The creative inventory is an AbstractContainerScreen too, and every scroll/tab switch
        // refills its 45 slots with a new page of items the player is mostly just scrolling past --
        // pretranslating them ate the per-minute request budget the player actually needed for the
        // item they then stopped to hover. Hover translation still works there as usual.
        if (containerScreen instanceof CreativeModeInventoryScreen) return;

        for (Slot slot : containerScreen.getMenu().slots) {
            ItemStack stack = slot.getItem();
            if (stack.isEmpty()) continue;

            String renderedText = stack.getHoverName().getString();
            if (textInCache(renderedText)) continue;
            if (tryOfficialTranslationForItemName(stack, renderedText)) continue;

            try {
                requestTranslateItemStackToTraditionalChinese(renderedText, stack);
            } catch (IOException | InterruptedException e) {
                LOGGER.warn("Failed to pretranslate container item: " + e.getMessage());
            }
        }
    }

    /**
     * Writes an official-lookup hit into the cache. When the target language is the one the game
     * is already displaying (follow_game_language with an English game, or a zh_tw game targeting
     * zh_tw), the "official translation" is the rendered text itself -- caching it verbatim made
     * every tooltip append a second copy ("When in Main Hand: When in Main Hand:", "Spruce Planks
     * Spruce Planks"). Store "" instead: same meaning as the isAlreadyInTargetLanguage skip, i.e.
     * "nothing to show", which resolveOrRequestTranslation turns into "append nothing".
     */
    private static void cacheOfficialTranslation(String renderedText, String officialTranslation) {
        translationCache.put(keyFor(renderedText), isEchoOf(renderedText, officialTranslation) ? "" : officialTranslation);
        cacheDirty = true;
    }

    /**
     * True when {@code translated} is just {@code source} again, ignoring all whitespace (including
     * the full-width U+3000). Whitespace-insensitive because the AI often drops or adds a space in
     * an already-target-language line ("鋒利 III" -> "鋒利III"), and a strict strip().equals() let
     * that through as a duplicate "鋒利 III 鋒利III" append.
     */
    static boolean isEchoOf(String source, String translated) {
        return stripAllWhitespace(source).equals(stripAllWhitespace(translated));
    }

    private static String stripAllWhitespace(String s) {
        return s.replaceAll("[\\s\\u3000]+", "");
    }

    /**
     * Item/block display-name short-circuit: if the item's own registry translation key already
     * has an official translation for the current target language, use it directly instead of
     * calling the AI. Scoped ONLY to the item's default name (tooltip line 0) -- ordinary lore
     * text has no stable translation key at all, so this can't extend to lore lines; those keep
     * going through the AI path unchanged. Returns true (and populates the cache) on a hit.
     */
    public static boolean tryOfficialTranslationForItemName(ItemStack stack, String renderedText) {
        if (stack == null || stack.isEmpty()) return false;

        // the stack-aware overload, NOT the bare no-arg getDescriptionId(): vanilla's own
        // ItemStack.getHoverName() -> getDescriptionId(this) uses the stack-aware key, and some
        // items override ONLY that overload to compute a stack-dependent key (e.g. TippedArrowItem
        // returns a different key per potion effect -- "Arrow of Healing" vs "Arrow of Harming" is
        // NOT the same translation key). The no-arg version silently returns the wrong, generic
        // key for those items, so the lookup key here must match what's actually rendered.
        String key = stack.getItem().getDescriptionId(stack);
        // the safety check inside lookup() must compare against whatever language the game is
        // ACTUALLY showing right now, not always English -- a Chinese-UI client renders "羊毛",
        // not "Wool", so that's what has to match zh_tw's official value, not en_us's.
        String currentGameLanguage = Minecraft.getInstance().getLanguageManager().getSelected();
        String officialTranslation = OfficialTranslationLookup.lookup(key, currentGameLanguage, resolveTargetLanguage(), renderedText);
        if (officialTranslation == null) return false;

        cacheOfficialTranslation(renderedText, officialTranslation);
        cacheDirty = true;
        LOGGER.debug("Used official translation for " + key + ": " + renderedText + " -> " + officialTranslation);
        return true;
    }

    /**
     * Same short-circuit idea as {@link #tryOfficialTranslationForItemName}, but for an
     * enchantment tooltip line ("Sharpness V"). Scoped to enchantments specifically -- NOT
     * potion/status-effect lines, which embed a live remaining-duration string that's never the
     * same text twice, so there's nothing stable to match against at all.
     */
    public static boolean tryOfficialTranslationForEnchantmentLine(ItemStack stack, String renderedText) {
        if (stack == null || stack.isEmpty() || !stack.isEnchanted()) return false;

        String currentGameLanguage = Minecraft.getInstance().getLanguageManager().getSelected();
        String officialTranslation = OfficialTranslationLookup.lookupEnchantmentLine(stack, currentGameLanguage, resolveTargetLanguage(), renderedText);
        if (officialTranslation == null) return false;

        cacheOfficialTranslation(renderedText, officialTranslation);
        cacheDirty = true;
        LOGGER.debug("Used official enchantment translation: " + renderedText + " -> " + officialTranslation);
        return true;
    }

    // Argument-free ("flat") vanilla translation keys that can appear as a standalone tooltip
    // line with no dynamic content -- same short-circuit idea as an item/enchantment name, just
    // for headers vanilla builds elsewhere in ItemStack/PotionContents/SmithingTemplateItem.
    // Verified against the real en_us.json shipped in the client jar and the decompiled callers
    // (see tools/verify-official-translation). Adding a key here is always safe: one that never
    // matches the currently rendered line just falls through to the AI path unchanged.
    private static final String[] KNOWN_FLAT_TOOLTIP_KEYS = {
            // ItemStack.addAttributeTooltips(), one per EquipmentSlotGroup: "When in Main Hand"
            "item.modifiers.any", "item.modifiers.mainhand", "item.modifiers.offhand", "item.modifiers.hand",
            "item.modifiers.feet", "item.modifiers.legs", "item.modifiers.chest", "item.modifiers.head",
            "item.modifiers.armor", "item.modifiers.body",
            // PotionContents.addPotionTooltip(): header shown above potion-effect lines on
            // potions, tipped arrows, suspicious stew, etc. -- "When Applied:"
            "potion.whenDrank",
            // SmithingTemplateItem.appendHoverText(): "Applies to:" / "Ingredients:" -- only the
            // title lines, not the value lines below them (those are prefixed with a leading
            // space and differ per template, so they're left to the AI path).
            "item.smithing_template.applies_to", "item.smithing_template.ingredients",
    };

    /**
     * Same short-circuit idea as {@link #tryOfficialTranslationForItemName}, but for a
     * standalone header line with no dynamic content -- see {@link #KNOWN_FLAT_TOOLTIP_KEYS}.
     * Does NOT cover lines that interpolate a formatted value into a translatable template
     * (e.g. "Attack Speed: +1.5", "Luck (00:37)") -- those need actual template substitution to
     * reconstruct, not just a flat key lookup; see tryOfficialTranslationForAttributeModifierLine
     * for the one such case this mod does handle.
     */
    public static boolean tryOfficialTranslationForKnownFlatLine(String renderedText) {
        String currentGameLanguage = Minecraft.getInstance().getLanguageManager().getSelected();
        String targetLanguage = resolveTargetLanguage();
        for (String key : KNOWN_FLAT_TOOLTIP_KEYS) {
            String officialTranslation = OfficialTranslationLookup.lookup(key, currentGameLanguage, targetLanguage, renderedText);
            if (officialTranslation != null) {
                cacheOfficialTranslation(renderedText, officialTranslation);
                cacheDirty = true;
                LOGGER.debug("Used official translation for " + key + ": " + renderedText + " -> " + officialTranslation);
                return true;
            }
        }
        return false;
    }

    /**
     * Same short-circuit idea, for an attribute-modifier VALUE line ("Attack Speed: +1.5").
     * Reconstructs vanilla's own parameterized template (verified against the real en_us.json
     * shipped in the client jar, e.g. "attribute.modifier.plus.0" = "+%s %s") rather than a
     * simple flat key; see OfficialTranslationLookup.lookupAttributeModifierLine for the details.
     * Requires the local player for the common "Attack Damage"/"Attack Speed" lines specifically
     * (those add the player's own base attribute value); a null player just means those two won't
     * match, not a crash.
     */
    public static boolean tryOfficialTranslationForAttributeModifierLine(ItemStack stack, String renderedText) {
        if (stack == null || stack.isEmpty()) return false;

        String currentGameLanguage = Minecraft.getInstance().getLanguageManager().getSelected();
        String officialTranslation = OfficialTranslationLookup.lookupAttributeModifierLine(
                stack, Minecraft.getInstance().player, currentGameLanguage, resolveTargetLanguage(), renderedText);
        if (officialTranslation == null) return false;

        cacheOfficialTranslation(renderedText, officialTranslation);
        cacheDirty = true;
        LOGGER.debug("Used official attribute modifier translation: " + renderedText + " -> " + officialTranslation);
        return true;
    }

    /**
     * Shared "what should this tooltip line show" decision, used by BOTH tooltip systems this
     * mod hooks: the vanilla inventory tooltip (RenderTooltipEvent) and the Jade in-world
     * tooltip (TestTooltipCollectedCallback). Before #20 each call site duplicated this chain by
     * hand, and the Jade path had silently fallen behind -- it never got isModNameLine or any of
     * the official-lookup short-circuits (#12/#14/#15/#18), so hovering an item with Jade (as
     * opposed to hovering it in an inventory slot) always sent every line to the AI, including
     * plain "Minecraft"/"FTB Quests" mod-name lines the AI just echoes back unchanged. Routing
     * both call sites through one method means a lookup added here can never miss one of them
     * again.
     *
     * isFirstLine should be true only for the line carrying the item/block's own display name
     * (index 0 in both tooltip systems). Returns the text to append if a translation is already
     * available (cache hit or an official-lookup hit), or null if nothing is available yet -- an
     * AI request may have been kicked off in that case (unless {@link #isModNameLine} matched,
     * in which case the caller should skip the line entirely; check that separately first).
     */
    /**
     * A blank cached value means "already in the target language, nothing to show" (the
     * isAlreadyInTargetLanguage skip, a same-language official hit, an AI echo of the source).
     * Returned as null so every caller's existing "translated == null -> leave the line alone"
     * branch handles it, instead of appending a lone " " to the line.
     */
    private static String cachedForDisplay(String renderedText) {
        String cached = getTranslationFromCache(renderedText);
        return cached == null || cached.isBlank() ? null : cached;
    }

    public static String resolveOrRequestTranslation(ItemStack stack, String renderedText, boolean isFirstLine) throws IOException, InterruptedException {
        if (textInCache(renderedText)) return cachedForDisplay(renderedText);
        if (isFirstLine && tryOfficialTranslationForItemName(stack, renderedText)) return cachedForDisplay(renderedText);
        if (!isFirstLine && tryOfficialTranslationForEnchantmentLine(stack, renderedText)) return cachedForDisplay(renderedText);
        if (!isFirstLine && tryOfficialTranslationForKnownFlatLine(renderedText)) return cachedForDisplay(renderedText);
        if (!isFirstLine && tryOfficialTranslationForAttributeModifierLine(stack, renderedText)) return cachedForDisplay(renderedText);

        if (isFirstLine) {
            requestTranslateItemStackToTraditionalChinese(renderedText, stack);
        } else {
            requestTranslateToTraditionalChinese(renderedText);
        }
        return null;
    }

    public static void requestTranslateItemStackToTraditionalChinese(String textInEnglish, ItemStack stack) throws IOException, InterruptedException {
        // !isEmpty(): GuiGraphics.renderComponentTooltip(Font, List<Component>, x, y) fires
        // GatherComponents with ItemStack.EMPTY (e.g. vanilla's SHOW_ENTITY chat hover on a death
        // message's killer name), and line 0 lands here -- that used to render an empty stack into
        // a fully transparent 64x64 PNG and send it to a vision provider as the "item icon".
        // Batch mode packs many texts into one request, and a request carries at most one image --
        // so item names are queued as plain text there (see Config.ENABLE_BATCH_TRANSLATION).
        if (stack != null && !stack.isEmpty() && !IN_FLIGHT.contains(keyFor(textInEnglish)) && Config.ENABLE_ICON_CONFIG.get()
                && !Config.ENABLE_BATCH_TRANSLATION.get()) {
            if (!TranslationRouter.hasGlobalCapacityNow()) return; // E3: don't render an icon for a job the router will drop
            RenderSystem.recordRenderCall(() -> {
                String image = getItemStackImage(stack);
                try {
                    requestTranslateToTraditionalChinese(textInEnglish, image, false);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                } catch (InterruptedException e) {
                    throw new RuntimeException(e);
                }
            });
        } else {
            requestTranslateToTraditionalChinese(textInEnglish);
        }

    }

    public static void requestTranslateToTraditionalChinese(String textInEnglish,
                                                            String image,
                                                            boolean isScreenShot)
            throws IOException, InterruptedException {

        String fixedText = textInEnglish;

        if (TargetLanguage.isAlreadyInTargetLanguage(resolveTargetLanguage(), fixedText)) {
            translationCache.put(keyFor(fixedText), "");
            cacheDirty = true;
            // temporary diagnostic logging (same reason as the other [DIAG] lines: this early
            // return happens BEFORE those, so without this the log would look "clean" for a case
            // that actually took this branch, hiding rather than revealing the real cause)
            LOGGER.info("[DIAG] resolvedTargetLanguage=" + resolveTargetLanguage()
                    + " already in target language, skipping translation: " + fixedText);
            return;
        }

        // Job identity resolved ONCE here, reused verbatim for IN_FLIGHT and the eventual cache
        // write-back below -- never re-derived mid-flight (mailbox review round 023/024, point R2).
        TranslationCacheKey jobKey = keyFor(fixedText);

        // Batch mode: don't send anything from here (this runs every frame per visible line) --
        // just queue the text; dispatchPendingTranslations() packs the queue into one request per
        // tick. Queuing is free, so unlike the direct path below there's no global-capacity peek:
        // a text waiting for the RPM window to reopen simply stays queued (and visible in the HUD
        // "pending" count) instead of being dropped and re-fired every frame.
        if (!isScreenShot && Config.ENABLE_BATCH_TRANSLATION.get()) {
            if (fixedText.isBlank()) {
                translationCache.put(jobKey, "");
                cacheDirty = true;
                return;
            }
            if (IN_FLIGHT.contains(jobKey)) return;
            Long failedAt = RECENT_FAILURE.get(jobKey);
            if (failedAt != null && System.currentTimeMillis() - failedAt < FAILED_TEXT_RETRY_DELAY_MILLIS) return;
            enqueuePending(jobKey, fixedText, false);
            return;
        }

        if (isScreenShot) {
            if (screenshotTranslating) return;
        } else {
            if (IN_FLIGHT.contains(jobKey)) return;
            Long failedAt = RECENT_FAILURE.get(jobKey);
            if (failedAt != null && System.currentTimeMillis() - failedAt < FAILED_TEXT_RETRY_DELAY_MILLIS) return;
            // E3: same peek as requestTranslateItemStackToTraditionalChinese -- also keeps the
            // [DIAG] line below to requests that can actually be sent, instead of one per dropped
            // retry per tick (that line is unchanged, only no longer spammed by doomed attempts).
            if (!TranslationRouter.hasGlobalCapacityNow()) return;
            // The old text-keyed 429 backoff check (RETRY_AFTER/RETRY_ATTEMPTS) that used to live
            // here is gone, not merely moved -- TranslationRouter's hard filter now checks each
            // CANDIDATE provider's own ProviderRuntimeState cooldown before ever selecting it, which
            // is what replaces this (mailbox review round 023, point R1: the old maps were keyed by
            // TEXT, so a 429 from one provider blocked retries for a completely unrelated text).
        }

        // temporary diagnostic logging (issue: translation comes back unchanged/English even
        // though the game language is zh_tw) -- LOGGER.debug doesn't show up at NeoForge's
        // default log level, hence .info() here so it actually lands in logs/latest.log. Which
        // provider actually ends up handling this job is no longer a single fixed "endpoint" (see
        // the per-attempt [DIAG] logs in TranslationRouter instead) -- provider_mode is what's
        // actually stable and worth logging at this call site.
        LOGGER.info("[DIAG] provider_mode=" + Config.PROVIDER_MODE.get()
                + " resolvedTargetLanguage=" + resolveTargetLanguage()
                + " followGameLanguage=" + Config.FOLLOW_GAME_LANGUAGE.get()
                + " configTargetLanguage=" + Config.TARGET_LANGUAGE.get()
                + " gameSelectedLanguage=" + Minecraft.getInstance().getLanguageManager().getSelected()
                + " textToTranslate=" + fixedText);

        // Unified blank-text guard (previously only Gemini's own setupRequest had this -- the
        // Ollama/Mistral builders just returned null on blank text without caching "", so blank
        // text would silently re-attempt and re-log a warning every single time it was
        // encountered; consolidating onto the adapter-agnostic call site is also what fixes that).
        if (fixedText.isBlank()) {
            translationCache.put(keyFor(fixedText), "");
            cacheDirty = true;
            return;
        }

        sendSingle(jobKey, fixedText, image, isScreenShot);
    }

    /** One text (or one screenshot) -> one request. The original, pre-batching send path; batch
     *  mode still uses it for a text that has to go alone (see {@link PendingText#solo}). */
    private static void sendSingle(TranslationCacheKey jobKey, String fixedText, @Nullable String image,
                                   boolean isScreenShot) {
        String prompt = isScreenShot ? resolvePrompt(true) : resolvePrompt(false) + "\n" + fixedText;
        // The old per-request vision-capability gate (mailbox review round 017, point O1) that used
        // to live here, keyed off a single pre-resolved provider's own supportsVision, is gone --
        // TranslationRouter now makes this decision PER CANDIDATE, since which provider actually
        // ends up serving the job is dynamic: VisionRequirement.REQUIRED (screenshot) hard-excludes
        // any candidate that can't accept an image at all (see TranslationRouter.hardFilter, and
        // handleTranslationFailure's UNSUPPORTED_CAPABILITY case below for the player-facing
        // message this produces if literally none of the enabled providers support vision);
        // VisionRequirement.OPTIONAL (item icon) keeps a text-only candidate eligible and simply
        // omits the image for that specific attempt (see TranslationRouter.imageForAttempt) --
        // same silent-degrade behavior as before, just decided per-attempt instead of once upfront.
        VisionRequirement visionRequirement = isScreenShot ? VisionRequirement.REQUIRED
                : (image != null ? VisionRequirement.OPTIONAL : VisionRequirement.NONE);
        TranslationJob job = new TranslationJob(jobKey, prompt, image, isScreenShot, visionRequirement);
        int generation = cacheGeneration.get();

        if (isScreenShot) screenshotTranslating = true; else IN_FLIGHT.add(jobKey);

        TranslationRouter.translate(job).whenComplete((result, throwable) -> {
            if (isScreenShot) screenshotTranslating = false; else IN_FLIGHT.remove(jobKey);

            if (throwable != null) {
                // TranslationRouter.translate's own contract is to always complete normally for
                // every EXPECTED failure path -- reaching here means a genuine bug in that class,
                // not a translated/classified failure. Must never crash: this callback can run on
                // an HTTP client worker thread, not the render thread.
                LOGGER.warn("TranslationRouter.translate completed exceptionally (this should not happen): "
                        + throwable.getMessage());
                return;
            }

            if (!result.succeeded()) {
                if (!isScreenShot) RECENT_FAILURE.put(jobKey, System.currentTimeMillis());
                handleTranslationFailure(result.finalFailure(), isScreenShot);
                return;
            }

            if (!isScreenShot) RECENT_FAILURE.remove(jobKey);
            String translatedText = cleanText(result.translatedText());
            if (isScreenShot) {
                showScreenShotResult(translatedText);
            } else if (generation != cacheGeneration.get()) {
                LOGGER.debug("Discarding translation started before the cache was cleared: " + fixedText);
            } else {
                // Same jobKey as IN_FLIGHT.add() above, not a re-resolved keyFor(fixedText) -- if
                // Config.TARGET_LANGUAGE changed mid-flight (possible now that a job can span
                // several sequential provider attempts), this still writes to the language bucket
                // the job actually started under, never a wrong/currently-live one (round 023/024,
                // point R2 again).
                // An AI that echoes the source back unchanged (a brand name, an already-target-
                // language line) would otherwise be appended as a duplicate copy of the line; ""
                // is the same "nothing to show" marker cachedForDisplay() turns into no append.
                translationCache.put(jobKey, isEchoOf(fixedText, translatedText) ? "" : translatedText);
                cacheDirty = true;
                LOGGER.debug("Translated: " + fixedText + " -> " + translatedText + " (via " + result.providerUsed() + ")");
            }
            resetHttpErrorFlags();
        });
    }

    /** Maps a clean job failure to the same player-facing chat messages {@code handleHttpError}
     *  used to show directly from a raw HTTP status code -- now driven by {@link
     *  ProviderFailureType}, TranslationRouter's classification, since a job might have tried
     *  several providers before finally giving up. A null failure means nothing actually happened
     *  (global budget exhaustion, or every attempt this job made was a provider-budget skip rather
     *  than a real network call) -- matches the pre-Router "dropped, not queued" semantics: say
     *  nothing, a later render tick retries naturally (mailbox review round 027, point V2). */
    private static void handleTranslationFailure(@Nullable ProviderFailureType failure, boolean isScreenShot) {
        if (failure == null) return;

        switch (failure) {
            case AUTH -> showMessage(
                    "Translation failed! Check Your API Key in config!",
                    "無法翻譯! 請檢查你的 config 資料夾的 API KEY",
                    ChatFormatting.YELLOW,
                    () -> hasShowAPIKEYError,
                    () -> hasShowAPIKEYError = true
            );
            case RATE_LIMIT -> showMessage(
                    "Translation failed! You request too frequently (RPM exceeded)",
                    "無法翻譯! 請求過快導致超過 RPM 限制",
                    ChatFormatting.YELLOW,
                    () -> hasShowRequestTooFrequentError,
                    () -> hasShowRequestTooFrequentError = true
            );
            case TIMEOUT, CONNECTION -> showMessage(
                    "Translate failed! Check Your Internet Connection",
                    "無法翻譯! 請檢查網路連線",
                    ChatFormatting.YELLOW,
                    () -> hasShowConnectionError,
                    () -> hasShowConnectionError = true
            );
            case UNSUPPORTED_CAPABILITY -> {
                // Only reachable for a screenshot job -- an item-icon job uses
                // VisionRequirement.OPTIONAL, which TranslationRouter.hardFilter never excludes a
                // candidate for (see that class's javadoc); only REQUIRED (screenshot) can produce
                // this. No text-only fallback exists for screenshot translation, matching the old
                // pre-Router vision gate's own reasoning (mailbox review round 017, point O1).
                if (isScreenShot) {
                    Minecraft.getInstance().execute(() -> {
                        if (Minecraft.getInstance().player != null) {
                            Minecraft.getInstance().player.sendSystemMessage(
                                    Component.translatable(MicrodaerysTranslatorClient.MODID + ".translator.vision_unsupported")
                                            .withStyle(ChatFormatting.YELLOW));
                        }
                    });
                }
            }
            case NO_ELIGIBLE_PROVIDER -> showMessage(
                    "Translation failed! No provider is enabled/configured -- check Manage Providers in config.",
                    "無法翻譯! 目前沒有任何已啟用/已設定的翻譯 Provider，請至設定的 Manage Providers 檢查",
                    ChatFormatting.RED,
                    () -> hasShowNoEligibleProviderError,
                    () -> hasShowNoEligibleProviderError = true
            );
            case SERVER, BAD_REQUEST, MALFORMED_RESPONSE, UNKNOWN -> showMessage(
                    "Translation failed! (" + failure + ")",
                    "翻譯失敗! (" + failure + ")",
                    ChatFormatting.RED,
                    () -> hasShowOtherError,
                    () -> hasShowOtherError = true
            );
        }
    }

    private static void showMessage(String en,
                                    String zh,
                                    ChatFormatting color,
                                    BooleanSupplier flagCheck,
                                    Runnable flagSet) {

        Minecraft.getInstance().execute(() -> {
            if (Minecraft.getInstance().player != null && !flagCheck.getAsBoolean()) {
                Minecraft.getInstance().player.sendSystemMessage(
                        Component.literal(en).withStyle(color));
                Minecraft.getInstance().player.sendSystemMessage(
                        Component.literal(zh).withStyle(color));
                flagSet.run();
            }
        });
    }

    private static void showScreenShotResult(String translatedText) {

        Minecraft.getInstance().execute(() -> {
            if (Minecraft.getInstance().player != null) {
                Minecraft.getInstance().player.sendSystemMessage(
                        Component.literal("螢幕翻譯結果:\n" + translatedText)
                                .withStyle(Translator.translatedStyle)
                );
                sendDataToScreen(translatedText);
            }
        });
    }

    private static String cleanText(String text) {
        return text.replace("\n", " ")
                .replaceAll("\\p{Cntrl}", "")
                .trim();
    }

    private static void resetHttpErrorFlags() {
        hasShowAPIKEYError = false;
        hasShowRequestTooFrequentError = false;
        hasShowOtherError = false;
        hasShowConnectionError = false;
    }

    /**
     * R1 / #5: with follow_game_language=true (the default) and an English game UI, the target
     * resolves to en_us, so isAlreadyInTargetLanguage() caches "" for every ASCII line and the mod
     * shows nothing but English everywhere -- no error, no chat message, only a [DIAG] log line.
     * Called once per world join (PlayerJoinWorldEvent). follow=false with en_us chosen by hand is
     * a legitimate setup (e.g. translating a Chinese UI into English) and is left alone. Both lines
     * read from the en_us/zh_tw lang files explicitly, matching showMessage's English + Chinese
     * convention, rather than resolving the key in the (English) UI language twice.
     */
    public static void warnIfTargetFollowsEnglishGameLanguage() {
        if (!TargetLanguage.isInheritedEnglishTarget(Config.FOLLOW_GAME_LANGUAGE.get(), resolveTargetLanguage())) return;
        String key = MicrodaerysTranslatorClient.MODID + ".translator.follow_language_is_english";
        showMessage(OfficialTranslationLookup.valueIn("en_us", key), OfficialTranslationLookup.valueIn("zh_tw", key),
                ChatFormatting.YELLOW, () -> false, () -> {});
    }

    /** Call whenever the provider pool configuration actually changes (e.g. {@code
     *  PendingTranslatorConfig.saveToConfig()}) -- the only event that can change whether {@code
     *  NO_ELIGIBLE_PROVIDER} still holds, unlike the other error flags which reset on the next
     *  successful translation (see {@link #hasShowNoEligibleProviderError}'s own javadoc, mailbox
     *  review round 029, point W1). Safe to call more often than strictly necessary -- resetting it
     *  when the condition still holds just means the message can show again, never a problem. */
    public static void resetProviderEligibilityErrorFlag() {
        hasShowNoEligibleProviderError = false;
    }

    private static void sendDataToScreen(String finalTranslatedText) {

        ScreenEventRender.setRenderText(finalTranslatedText);
    }
}
