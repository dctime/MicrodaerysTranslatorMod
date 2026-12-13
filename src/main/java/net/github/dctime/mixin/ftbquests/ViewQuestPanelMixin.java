package net.github.dctime.mixin.ftbquests;

import dev.ftb.mods.ftblibrary.ui.*;
import dev.ftb.mods.ftblibrary.ui.misc.CompactGridLayout;
import dev.ftb.mods.ftbquests.client.gui.quests.*;
import dev.ftb.mods.ftbquests.quest.Quest;
import net.github.dctime.Config;
import net.github.dctime.libs.*;
import net.github.dctime.libs.ftbquests.FormattedTextGetterSetter;
import net.github.dctime.libs.ftbquests.ICloseViewQuestButton;
import net.github.dctime.libs.ftbquests.IPinViewQuestButton;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.util.Mth;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

@Mixin(ViewQuestPanel.class)
public abstract class ViewQuestPanelMixin extends ModalPanel {

    @Shadow
    private TextField titleField;
    @Shadow
    private BlankPanel panelText;
    @Shadow
    private BlankPanel panelTasks;

    // Not a @Shadow: FTB Quests has flip-flopped on whether panelRewards is a field or only a local of
    // addWidgets() (local in 2001.4.14 / 2004.2.3, field in 2001.4.22 / 2101.1.34). A @Shadow crashes
    // where it's a local, an @Local crashes where it's a field, so neither is used. @Unique + prefixed
    // name also avoids clashing with the real field on versions that have one.
    @Unique
    private BlankPanel microdaery$panelRewards;


    @Shadow
    private final QuestScreen questScreen;
    @Shadow
    private Quest quest;
    @Shadow
    private BlankPanel panelContent;


    @Shadow
    private long lastScrollTime;

    @Shadow
    public abstract void addWidgets();

    private boolean isViewQuestPanelTranslated = false;
    private List<Boolean> isDescriptionTranslated = null;
    // -1 : standup, 0 : ready to resize, 1+: amount of translation left
    private int translationLeft = -1;

    // Tracks the parent's size as of the last resizeUI() call -- resizeUI() only used to run right
    // after translation finished, so toggling fullscreen (or any other window resize) later, while
    // the quest window stays open with translation already done, left height/position frozen at the
    // old screen size: a real gap between the modal's old bottom edge and the new, taller screen.
    // onDraw runs every frame regardless of translation state, so it's used here to notice a parent
    // resize and re-run resizeUI() to re-clamp/re-center for the new dimensions.
    private int lastParentWidth = -1;
    private int lastParentHeight = -1;

    private static final Logger LOGGER = LoggerFactory.getLogger(ViewQuestPanel.class);

    private void resetQuest() {
        titleField = null;
        panelText = null;
        panelTasks = null;
        microdaery$panelRewards = null;
        panelContent = null;
        refreshWidgets();
    }

    private ViewQuestPanelMixin(Panel panel, QuestScreen questScreen) {
        super(panel);
        this.questScreen = questScreen;
    }



    private void resizeUI() {
        // If the rewards panel couldn't be found (some future FTB Quests layout), skip re-layout
        // instead of NPE-crashing the quest screen.
        if (this.titleField == null || this.panelTasks == null || this.microdaery$panelRewards == null
                || this.panelText == null || this.panelContent == null) {
            return;
        }
        // Translation successful, do some ui adjustment
        // title width limit

        int width = Math.max(200, Math.max(this.titleField.width + 54, this.getWidth()));
        if (this.quest.getMinWidth() > 0) {
            width = Math.max(this.quest.getMinWidth(), width);
        }
//                else if (this.questScreen.getSelectedChapter().isPresent()) {
//                    if (this.questScreen.getSelectedChapter().get().getDefaultMinWidth() > 0) {
//                        width = Math.max(this.questScreen.getSelectedChapter().get().getDefaultMinWidth(), width);
//                    }
//                }
        this.setWidth(Math.max(width, this.getWidth()));
//                this.panelContent.setPosAndSize(0, Math.max(16, this.titleField.height + 8), this.getWidth(), 0);
//                this.panelContent.setHeight(this.height - 17);
        // TODO: Get quest screen and modify modal panel width
        // NOTE: NO NEED CUZ modalPanel is already viewQuestPanel
//                if (this.questScreen instanceof ModalPanelsGetter modalPanelsGetter) {
//                    ModalPanel modalPanel = modalPanelsGetter.getModalPanels().getFirst();
//                    if (modalPanel != null) {
//                        modalPanel.setWidth(this.getWidth());
//                    }
//                }
        this.setPos((this.parent.width - this.width) / 2, (this.parent.height - this.height) / 2);
        int w2 = this.getWidth()/2;

//                this.panelTasks.setPosAndSize(2, 16, w2 - 3, this.panelTasks.height);
//                this.microdaery$panelRewards.setPosAndSize(w2 + 2, 16, w2 - 3, this.microdaery$panelRewards.height);
//
        // tasks rewards ui resize
        int bsize = 18;
//                int at = this.panelTasks.align(new CompactGridLayout(bsize + 2));
//                int ar = this.microdaery$panelRewards.align(new CompactGridLayout(bsize + 2));
//                int height = Math.max(at, ar);

        this.titleField.setPosAndSize(27, 4, this.getWidth() - 54, this.titleField.height);
        this.panelTasks.setPosAndSize(2, 16, w2 - 3, this.panelTasks.height);
        this.microdaery$panelRewards.setPosAndSize(w2 + 2, 16, w2 - 3, this.panelTasks.height);
        int at = this.panelTasks.align(new CompactGridLayout(bsize + 2));
        int ar = this.microdaery$panelRewards.align(new CompactGridLayout(bsize + 2));
        int height = Math.max(at, ar);
        this.panelTasks.setHeight(height);
        this.microdaery$panelRewards.setHeight(height);
        int tox = (this.panelTasks.width - this.panelTasks.getContentWidth()) / 2;
        int rox = (this.microdaery$panelRewards.width - this.microdaery$panelRewards.getContentWidth()) / 2;
        int toy = (this.panelTasks.height - this.panelTasks.getContentHeight()) / 2;
        int roy = (this.microdaery$panelRewards.height - this.microdaery$panelRewards.getContentHeight()) / 2;

        for(Widget widgetTasks : this.panelTasks.getWidgets()) {
            widgetTasks.setX(widgetTasks.posX + tox);
            widgetTasks.setY(widgetTasks.posY + toy);
        }

        for(Widget widgetRewards : this.microdaery$panelRewards.getWidgets()) {
            widgetRewards.setX(widgetRewards.posX + rox);
            widgetRewards.setY(widgetRewards.posY + roy);
        }

        for (int widgetID = 0; widgetID < this.panelContent.getWidgets().size(); widgetID++) {
            Widget contentWidget = this.panelContent.getWidget(widgetID);
            if (contentWidget instanceof TextField taskOrRewardTextField) {
                int TaskTextID = 3;
                int RewardTextID = 4;
                if (widgetID == TaskTextID) {
                    // Task text field
                    taskOrRewardTextField.setPosAndSize(2, 2, w2 - 3, 13);
                    taskOrRewardTextField.setMaxWidth(this.getWidth());
                } else if (widgetID == RewardTextID) {
                    // Reward text field
                    taskOrRewardTextField.setPosAndSize(w2 + 2, 2, w2 - 3, 13);
                    taskOrRewardTextField.setMaxWidth(this.getWidth());
                }
            }

            if (contentWidget instanceof ColorWidget boarderWidget) {
                if (widgetID == 5) {
                    boarderWidget.setPosAndSize(w2, 0, 1, 16 + height + 6);
                } else if (widgetID == 6) {
                    boarderWidget.setPosAndSize(1, 16 + height + 6, this.getWidth() - 2, 1);
                }
            }
        }

        this.panelContent.setPosAndSize(0, Math.max(16, this.titleField.height + 8), this.getWidth(), this.panelContent.height);
//                this.panelText.setHeight(this.panelText.align(new WidgetLayout.Vertical(0, 1, 2)));
//                this.setHeight(Math.min(this.panelContent.getContentHeight() + this.titleField.height + 12, this.parent.height - 10));


        // TODO: adjust everything that got width
//                this.panelTasks.setPosAndSize(2, 16, w2 - 3, this.panelTasks.height);
//                this.microdaery$panelRewards.setPosAndSize(w2 + 2, 16, w2 - 3, this.panelTasks.width);

//                int at = this.panelTasks.align(new CompactGridLayout(bsize + 2));
//                int ar = this.microdaery$panelRewards.align(new CompactGridLayout(bsize + 2));
//                int height = Math.max(at, ar);
//                this.panelText.setPosAndSize(3, 16 + height + 12, this.getWidth() - 6, 0);
//                this.titleField.setPosAndSize(27, 4, width - 54, this.titleField.height);
//                this.panelContent.setHeight(this.panelContent.align(new WidgetLayout.Vertical(0, 1, 2)));
        // blankpanel

        // Re-wrap every text line to the (possibly wider, after a translated title) text width
        // FIRST, then measure: the old order measured panelText and only afterwards set the fields'
        // widths without re-wrapping, so the measured heights didn't match what was drawn.
        int textWidth = this.getWidth() - 6;
        for (Widget textWidget : this.panelText.getWidgets()) {
            if (textWidget instanceof FormattedTextGetterSetter reflowable) {
                reflowable.reflowToWidth(textWidth);
            }
        }
        this.panelText.setPosAndSize(3, 16 + height + 12, textWidth, 0);
        this.panelText.setHeight(this.panelText.align(new WidgetLayout.Vertical(0, 1, 2)));

        // Exactly FTB's own layout (ViewQuestPanel#addWidgets): modal height from panelContent's
        // content height, then panelContent -- which is panelText's parent and the panel that
        // actually SCROLLS -- sized to the modal. The old code measured panelText.posY+height as if
        // panelText sat directly under the modal (it doesn't), never resized panelContent, and
        // clamped the scroll on the modal instead of panelContent: the visible area and the scroll
        // range drifted apart, leaving a big empty band under translated text and a wheel that
        // stopped before the bottom of a quest translated while scrolling.
        // panelContent caches its content height (see PanelAccessor) -- reset it so the grown text
        // is actually counted; same for the modal's own cache.
        ((PanelAccessor) (Object) this.panelContent).microdaery$setContentHeight(-1);
        ((PanelAccessor) (Object) this.panelContent).microdaery$setContentWidth(-1);
        ((PanelAccessor) (Object) this).microdaery$setContentHeight(-1);
        ((PanelAccessor) (Object) this).microdaery$setContentWidth(-1);
        this.setHeight(Math.min(this.panelContent.getContentHeight() + this.titleField.height + 12, this.parent.height - 10));
        this.setPos(this.posX, (this.parent.height - this.height) / 2);
        this.panelContent.setHeight(this.height - 17);
        this.lastParentWidth = this.parent.width;
        this.lastParentHeight = this.parent.height;
        int iconSize = Math.min(16, this.titleField.height + 2);
        for (Widget viewWidget : this.getWidgets()) {
            if (viewWidget instanceof ICloseViewQuestButton) {
                viewWidget.setPosAndSize(this.getWidth() - iconSize - 2, 4, iconSize, iconSize);
            } else if (viewWidget instanceof IPinViewQuestButton) {
                viewWidget.setPosAndSize(this.getWidth() - iconSize * 2 - 4, 4, iconSize, iconSize);
            } else if (Objects.equals(viewWidget.getTitle(), Component.translatable("ftbquests.gui.no_dependants")) ||
                    Objects.equals(viewWidget.getTitle(), Component.translatable("ftbquests.gui.view_dependants"))) {
                viewWidget.setPosAndSize(this.getWidth() - 13, this.panelContent.posY + 2, 13, 13);
            }
        }
        // E2: scrolling used to be locked (mouseScrolled cancelled + setScrollY(0) every
        // frame) until every paragraph was translated -- with RPM exhausted, a provider in
        // cooldown or no network that was "forever", so a long quest's lower half could
        // never be read, not even in English. Scrolling stays enabled; a translation landing (or
        // a parent resize) changes the content height under the current offset, so re-clamp it
        // here -- on panelContent, the scroll container (Panel.setScrollY itself doesn't clamp;
        // movePanelScroll does the same clamp on each wheel tick).
        this.panelContent.setScrollY(Mth.clamp(this.panelContent.getScrollY(), 0,
                Math.max(0, this.panelContent.getContentHeight() - this.panelContent.height)));
        // In FTB's layout the modal itself never scrolls; an offset the old code path could leave
        // on it would shift the whole panel (title included) inside its own frame.
        setScrollY(0);
    }

    @Inject(method = "draw", at = @At("HEAD"))
    public void onDraw(GuiGraphics graphics, Theme theme, int x, int y, int w, int h, CallbackInfo ci) {
        if (!Config.ENABLE_FTB_QUEST_TRANSLATION.get()) return;
        if (Translator.getDeletingTranslationKeyHold()) {
            resetQuest();
        }

        // The screen resizing (e.g. toggling fullscreen) while this modal is already open and fully
        // translated doesn't fire any callback here on its own -- resizeUI() otherwise only runs as
        // part of the translation-completion loop below. Re-run it once the parent's size actually
        // changes so the modal's clamp/centering (see resizeUI()) catches up with the new screen
        // size instead of leaving a stale gap where the screen grew.
        if (isDescriptionTranslated != null
                && (this.parent.width != lastParentWidth || this.parent.height != lastParentHeight)) {
            resizeUI();
        }

        translateTitle();

        // setup isDescriptionTranslated
        if (isDescriptionTranslated == null) {
            isDescriptionTranslated = new ArrayList<>(panelText.getWidgets().size());
            translationLeft = 0;
            for (int widgetIndex = 0; widgetIndex < panelText.getWidgets().size(); widgetIndex++) {
                if (panelText.getWidgets().get(widgetIndex) instanceof FormattedTextGetterSetter formattedTextGetterSetter) {
                    isDescriptionTranslated.add(false);
                    translationLeft++;
                    LOGGER.debug("Add Translation Task, total: " + translationLeft + "Text: " + (formattedTextGetterSetter.getFormattedText().length > 0 ? formattedTextGetterSetter.getFormattedText()[0].getString() + "length: " + formattedTextGetterSetter.getFormattedText().length : "empty"));
                } else {
                    isDescriptionTranslated.add(true);
                }
            }
//            return;
        }

        // send requests for all texts.
        for (int widgetIndex = 0; widgetIndex < isDescriptionTranslated.size(); widgetIndex++) {
            if (isDescriptionTranslated.get(widgetIndex)) continue;
            // not translated yet, so we need to translate it
            Widget widget = panelText.getWidgets().get(widgetIndex);

            if (!(widget instanceof FormattedTextGetterSetter formattedTextGetter)) return;
            if (translateFormattedText(formattedTextGetter)) {
                isDescriptionTranslated.set(widgetIndex, true);
                resizeUI();
                this.updateMouseOver(this.getMouseX(), this.getMouseY());
                translationLeft--;
                LOGGER.debug("Translation Task Done, left: " + translationLeft);
            }
        }

        if (translationLeft == 0) {
            translationLeft = -1;
        }
    }

    @Inject(method = "onClosed", at = @At("HEAD"))
    public void onClosed(CallbackInfo ci) {
        LOGGER.debug("Warning OnClosed called, resetting translation state.");
        isViewQuestPanelTranslated = false;
        isDescriptionTranslated = null;
        translationLeft = -1;
    }

    @Override
    public void refreshWidgets() {
        super.refreshWidgets();
        isViewQuestPanelTranslated = false;
        isDescriptionTranslated = null;
        translationLeft = -1;
        LOGGER.debug("Warning refreshWidgets called, resetting translation state.");
    }

    @Inject(method = "setCurrentPage", at = @At("RETURN"))
    public void onSetCurrentPage(int page, CallbackInfo ci) {
        LOGGER.debug("Warning SetCurrentPage called, resetting translation state.");
        // Reset translation state when changing pages
        isViewQuestPanelTranslated = false;
        isDescriptionTranslated = null;
        translationLeft = -1;
    }

    // Captures the rewards panel without @Local/@Shadow (see the field comment): this used to be
    // @Local(name = "panelRewards"), which threw a critical InjectionError the moment the quest book
    // opened on FTB Quests 2001.4.22 (Soulrend pack), where it had become a field. Every checked
    // version (2001.4.14, 2001.4.22, 2004.2.3, 2101.1.34) adds the Tasks/Rewards/Text BlankPanels to
    // panelContent in that order, so pick the BlankPanel child that isn't panelTasks or panelText.
    @Inject(method = "addWidgets", at = @At("RETURN"))
    public void onAddWidgets(CallbackInfo ci) {
        this.microdaery$panelRewards = null;
        if (this.panelContent == null) return;
        for (Widget child : this.panelContent.getWidgets()) {
            if (child instanceof BlankPanel blankPanel && blankPanel != this.panelTasks && blankPanel != this.panelText) {
                this.microdaery$panelRewards = blankPanel;
                break;
            }
        }
    }

    private boolean translateFormattedText(FormattedTextGetterSetter formattedTextGetter) {
        if (formattedTextGetter.getFormattedText().length < 1) {
            LOGGER.debug("FormattedText is empty, cannot translate.");
            return true;
        }

        String totalText = "";
        for (int translateTextIndex = 0; translateTextIndex < formattedTextGetter.getFormattedText().length; translateTextIndex++) {
            String translateText = formattedTextGetter.getFormattedText()[translateTextIndex].getString();
            totalText = totalText + " " + translateText;
        }

        if (Translator.textInCache(totalText)) {
//            System.out.println("TOTALTEXT: " + totalText + " " + Translator.getTranslationFromCache(totalText));
            formattedTextGetter.setTranslatedFormattedText(Translator.getTranslationFromCache(totalText));
            LOGGER.debug("Using cached translation for: " + totalText + " -> " + Translator.getTranslationFromCache(totalText));

            return true;
        } else {
//            LOGGER.debug("Translating text: " + totalText);
            try {
                Translator.requestTranslateToTraditionalChinese(totalText);
            } catch (IOException ex) {
                LOGGER.warn("IO Exception while translating: " + ex.getMessage());
            } catch (InterruptedException ex) {
                LOGGER.warn("Interrupted Exception while translating: " + ex.getMessage());
            }
        }
        return false;
    }

    private void translateTitle() {
        if (isViewQuestPanelTranslated) {
//            System.out.println("Title field already translated, skipping translation.");
            return;
        }

        if (!(titleField instanceof FormattedTextGetterSetter formattedTextGetter) || formattedTextGetter.getFormattedText().length < 1) {
            LOGGER.warn("Title field is not an instance of FormattedTextGetter, cannot translate.");
            return;
        }

        if (translateFormattedText(formattedTextGetter)) {
            // Translation successful, set the translated flag
            isViewQuestPanelTranslated = true;
            resizeUI();
        }
    }
}
