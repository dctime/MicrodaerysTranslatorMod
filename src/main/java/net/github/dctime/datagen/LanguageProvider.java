package net.github.dctime.datagen;

import net.github.dctime.Config;
import net.github.dctime.MicrodaerysTranslatorClient;
import net.minecraft.data.PackOutput;

/**
 * English (en_us) strings. Also the fallback locale Minecraft uses for any key missing from the
 * player's actual language file (e.g. {@link LanguageProviderZhTw}) -- so every key that exists
 * anywhere must exist here.
 * <p>
 * Each locale gets its OWN provider/file with ONLY that language's text -- not one string with
 * both languages crammed together ("(中文) English"), which was this project's older convention
 * for a handful of short config-comment labels. That convention breaks down badly for full GUI
 * text: every label becomes roughly twice as long as it needs to be, which is exactly what
 * doesn't fit in a fixed-width button, and a Chinese-speaking player still has to visually parse
 * past an English half (and vice versa) they never asked to see. Minecraft's own translation
 * system already resolves {@code Component.translatable(key)} against whatever locale the player
 * has selected -- that's what per-locale files are for.
 */
public class LanguageProvider extends net.neoforged.neoforge.common.data.LanguageProvider {

    public LanguageProvider(PackOutput output) {
        super(output, MicrodaerysTranslatorClient.MODID, "en_us");
    }

    @Override
    protected void addTranslations() {
        add("key." + MicrodaerysTranslatorClient.MODID + ".delete_translation_cache", "Delete Translation Cache");
        add("key." + MicrodaerysTranslatorClient.MODID + ".show_translation_in_gui", "Show Translation in GUI (Hold)");
        add("key." + MicrodaerysTranslatorClient.MODID + ".delete_showing_translation", "Delete Displayed Translation (Hold)");
        add("key.categories." + MicrodaerysTranslatorClient.MODID + ".key_mapping_category", "Google AI Studio Translator");
        add(MicrodaerysTranslatorClient.MODID + ".configuration." + Config.API_KEY_PATH, "API Key");
        add(MicrodaerysTranslatorClient.MODID + ".configuration." + Config.MODEL_NAME_PATH, "Model Name");
        add(MicrodaerysTranslatorClient.MODID + ".configuration." + Config.PROMPT_PATH, "Prompt");
        add(MicrodaerysTranslatorClient.MODID + ".configuration." + Config.PROMPT_SCREENSHOT_PATH, "Prompt for Screenshot Translation");
        add(MicrodaerysTranslatorClient.MODID + ".configuration." + Config.ENABLE_JADE_CONFIG_PATH, "Enable Jade Integration");
        add(MicrodaerysTranslatorClient.MODID + ".configuration." + Config.ENABLE_FTB_QUEST_TRANSLATION_PATH, "Enable FTB Quests Integration");
        add(MicrodaerysTranslatorClient.MODID + ".configuration." + Config.ENABLE_TOOLTIP_TRANSLATION_PATH, "Enable Tooltip Translation");
        add(MicrodaerysTranslatorClient.MODID + ".configuration." + Config.ENABLE_ADVANCEMENTS_CONFIG_PATH, "Enable Advancements Translation");
        add(MicrodaerysTranslatorClient.MODID + ".configuration." + Config.ENABLE_SCREENSHOT_CONFIG_PATH, "Enable Screenshot Translation");
        add(MicrodaerysTranslatorClient.MODID + ".configuration." + Config.ENABLE_ICON_CONFIG_PATH, "Enable translation with icon for Jade and Tooltip (first line only)");
        add(MicrodaerysTranslatorClient.MODID + ".configuration." + Config.ENABLE_TRANSLATING_ANIMATION_CONFIG_PATH, "Enable translating animation");
        add(MicrodaerysTranslatorClient.MODID + ".configuration." + Config.TIMEOUT_DURATION_CONFIG_PATH, "Timeout Duration");
        add(MicrodaerysTranslatorClient.MODID + ".configuration." + Config.FEATURE_TOGGLE_PATH, "Feature Toggle");
        add(MicrodaerysTranslatorClient.MODID + ".configuration." + Config.ENDPOINT_CONFIG_PATH, "Endpoint");

        // === Runtime chat messages (Translator.java) ===
        // Only this one key exists here so far -- every OTHER chat message Translator.java sends
        // is still the older bilingual (English line + Chinese line) literal-string convention;
        // rewriting those to real per-locale lang keys is tracked separately (mailbox review #002
        // point G1, "the whole mod" follow-up), not done as part of this round. This key is new
        // (added alongside the 11-provider expansion's vision-capability check) and this round
        // already had the 10-locale lang infrastructure in place, so it went straight to a real
        // key instead of adding a third bilingual message to the pile.
        add(MicrodaerysTranslatorClient.MODID + ".translator.vision_unsupported",
                "Translation failed! The selected model does not support image input -- try a different model in the config screen.");
        // R1/#5: shown once on world join when follow_game_language resolves to en_us (see
        // Translator.warnIfTargetFollowsEnglishGameLanguage).
        add(MicrodaerysTranslatorClient.MODID + ".translator.follow_language_is_english",
                "The translation target is following your Minecraft language (English), so English text will not be translated. To translate it, turn off \"Follow Minecraft Language\" in this mod's config and choose a Target Language.");

        // === Custom config GUI (TranslatorConfigScreen / TranslatorAdvancedConfigScreen) ===
        String p = MicrodaerysTranslatorClient.MODID + ".config.";
        add(p + "title", "Microdaery's Translator");
        add(p + "options_button", "Microdaery's Translator...");

        add(p + "section.service", "Translation Service");
        add(p + "service", "Service");
        add(p + "provider.google", "Google AI Studio");
        add(p + "provider.nvidia", "NVIDIA NIM");
        add(p + "provider.groq", "Groq");
        add(p + "provider.openrouter", "OpenRouter");
        add(p + "provider.mistral", "Mistral AI");
        add(p + "provider.deepseek", "DeepSeek");
        add(p + "provider.cerebras", "Cerebras");
        add(p + "provider.anthropic", "Anthropic Claude");
        add(p + "provider.openai", "OpenAI");
        add(p + "provider.ollama", "Ollama (Local)");
        add(p + "provider.custom", "Custom Provider");

        // === Multi-Provider Router (mailbox review rounds 023-032) ===
        add(p + "provider_mode", "Provider Mode");
        add(p + "provider_mode.single", "Single");
        add(p + "provider_mode.single.tooltip", "Uses exactly one provider. No automatic fallback if it fails -- matches the mod's original behavior.");
        add(p + "provider_mode.priority", "Priority");
        add(p + "provider_mode.priority.tooltip", "Tries enabled providers in Priority order, falling back to the next one on a temporary failure (rate limit, timeout, connection error, server error).");
        add(p + "provider_mode.round_robin", "Round Robin");
        add(p + "provider_mode.round_robin.tooltip", "Rotates evenly among enabled, available providers.");
        add(p + "provider_mode.automatic", "Automatic");
        add(p + "provider_mode.automatic.tooltip", "Automatically picks the best available provider based on current load, recent failures, and latency, with Priority as a light tiebreaker. Still falls back on temporary failures. Recommended.");
        add(p + "manage_providers", "Manage Providers");
        add(p + "manage_providers.note", "Toggle providers on or off here. Reorder or configure a provider (API key, model, priority, requests/minute) via its Configure button.");
        add(p + "provider.configure", "Configure");
        add(p + "provider.enabled", "Enabled");
        add(p + "provider.priority", "Priority");
        add(p + "provider.priority.tooltip", "Lower number = tried first in Priority mode, and a light tiebreaker in Automatic mode. 1 = highest. Most players never need to change this. Click cycles up (wraps around); Shift+Click cycles back down.");
        add(p + "provider.rpm", "Requests per Minute (this provider)");
        add(p + "provider.rpm.tooltip", "This mod's suggested starting point for this provider's free tier -- not an official quota guarantee. Set this to match your own account's actual rate limit. Click cycles up (wraps around); Shift+Click cycles back down.");
        add(p + "provider.status", "Status");
        add(p + "provider.status.ready", "Ready");
        add(p + "provider.status.rate_limited", "Rate limited (%ss)");
        add(p + "provider.status.cooldown", "Cooling down (%ss)");
        add(p + "provider.status.invalid_key", "Invalid API key");
        add(p + "provider.status.cannot_connect", "Cannot connect");
        add(p + "provider.status.disabled", "Disabled");
        add(p + "provider.status.detail.untried", "(never tried)");
        add(p + "provider.status.detail", "(avg %ss, last tried %ss ago)");

        add(p + "model", "Model");
        add(p + "model.custom", "Custom...");
        add(p + "model.custom_id", "Custom Model ID");
        add(p + "api_key", "API Key");
        add(p + "api_key.show", "Show");
        add(p + "api_key.hide", "Hide");
        add(p + "api_key.paste", "Paste");
        add(p + "api_key.ollama_note", "Local service - API key not required");
        add(p + "test_connection", "Test Connection");
        add(p + "test_connection.testing", "Testing...");
        add(p + "test_connection.connected", "Connected");
        add(p + "test_connection.invalid_key", "Invalid API Key");
        add(p + "test_connection.rate_limited", "Rate limit exceeded");
        add(p + "test_connection.cannot_connect", "Cannot connect");
        add(p + "test_connection.http_error", "HTTP Error %s");
        add(p + "test_connection.model_not_found", "Model '%s' not found in list (list may be incomplete)");
        add(p + "test_connection.invalid_base_url", "Invalid Base URL");
        add(p + "test_connection.note", "Confirms connection & authorization only -- not a guarantee that translation requests will succeed");

        add(p + "custom_provider.name", "Provider Name");
        add(p + "custom_provider.base_url", "Base URL");
        add(p + "custom_provider.authentication", "Authentication");
        add(p + "custom_provider.authentication.bearer", "Bearer Token");
        add(p + "custom_provider.authentication.none", "None");
        add(p + "custom_provider.supports_images", "Supports Image Input");
        add(p + "custom_provider.privacy_note", "Requests and translation content are sent directly to the server configured above.");

        add(p + "section.language", "Language");
        add(p + "follow_game_language", "Follow Minecraft Language");
        add(p + "follow_game_language.tooltip", "Uses your current Minecraft language.");
        add(p + "target_language", "Target Language");
        add(p + "target_language.custom", "Custom/Unknown: %s");

        add(p + "section.features", "Translation Features");
        add(p + "feature.tooltip", "Item Tooltip");
        add(p + "feature.jade", "Jade Tooltip");
        add(p + "feature.ftbquests", "FTB Quests");
        add(p + "feature.advancements", "Advancements");
        add(p + "feature.screenshot", "Screenshot Translation");

        add(p + "advanced_settings", "Advanced Settings");
        add(p + "model_cache_note", "Changing provider or model does not automatically invalidate or clear old cached translations.");
        add(p + "clear_cache_confirm.title", "Clear Translation Cache?");
        add(p + "clear_cache_confirm.message", "Translation-related settings changed. Clear the existing %s cached translations?");

        // === Advanced screen ===
        add(p + "section.translation", "Translation");
        add(p + "include_icon", "Include Item Icon in Translation");
        add(p + "include_icon.tooltip", "Sends the item icon to supported vision models for better translation context.");
        add(p + "pretranslate_containers", "Pretranslate Container Items");
        add(p + "pretranslate_containers.tooltip", "Automatically translates visible container items before you hover over them. This may use more API requests.");
        add(p + "batch_translation", "Batch Translation");
        add(p + "batch_translation.tooltip", "Packs several pending texts into one AI request, greatly reducing requests per minute. While enabled, item icons are not sent.");
        add(MicrodaerysTranslatorClient.MODID + ".hud.translating_status", "Translating %1$s · Queued %2$s");
        add(p + "scan_models", "Scan Available Models");
        add(p + "scan_models.tooltip", "Lists this API key's models and sends each one tiny test request with a small image. Only models that answer (usable on your key right now, free tier included, and able to read images) are added to the model list, sorted by their measured response time, fastest first. Uses one request per model.");
        add(p + "scan_models.need_key", "Enter an API key first");
        add(p + "scan_models.listing", "Listing models...");
        add(p + "scan_models.progress", "Testing %1$s/%2$s");
        add(p + "scan_models.error", "Scan failed: %s");
        add(p + "scan_models.none", "No usable model found");
        add(p + "scan_models.done", "Found %s, sorted");
        add(p + "custom_prompt", "Custom Translation Prompt");
        add(p + "custom_prompt.builtin", "Use Built-in Prompt");
        add(p + "custom_prompt.custom", "Custom Prompt");
        add(p + "edit_custom_prompt", "Edit Custom Prompt");
        add(p + "edit_screenshot_prompt", "Edit Screenshot Prompt");
        add(p + "reset_to_builtin", "Reset to Built-in");

        add(p + "section.interface", "Interface");
        add(p + "translating_animation", "Show Translating Animation");
        add(p + "translating_animation.tooltip", "Shows a small animation on screen while waiting for a translation result.");

        add(p + "section.network", "Network");
        add(p + "timeout", "Request Timeout");
        add(p + "timeout.seconds", "%s sec");
        add(p + "timeout.custom", "Custom: %s sec");
        add(p + "rpm", "Requests per Minute");
        add(p + "rpm.tooltip", "Limits how many AI translation requests can be sent within 60 seconds. Lower this value if your provider returns HTTP 429. Click cycles up (wraps around); Shift+Click cycles back down.");
        add(p + "rpm.custom", "Custom: %s");

        add(p + "section.cache", "Cache");
        add(p + "clear_cache", "Clear Translation Cache (%s entries)");

        add(p + "prompt_edit.title", "Edit Custom Prompt");
        add(p + "prompt_edit.screenshot_title", "Edit Screenshot Prompt");
        add(p + "prompt_edit.hint", "Leave blank to use the built-in prompt");
    }
}
