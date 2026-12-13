package net.github.dctime.mixin.ftbquests;

import dev.ftb.mods.ftblibrary.ui.Panel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * FTB Library's Panel caches getContentWidth()/getContentHeight() and only resets the cache in
 * add()/align()/refreshWidgets(). A translation landing in the quest panel grows a text field
 * INSIDE panelText inside panelContent; align() on panelText resets panelText's cache but not
 * panelContent's -- so panelContent (the panel that actually scrolls) kept the pre-translation
 * content height, and the wheel stopped before the bottom of the now-longer quest text.
 * Setting the fields back to -1 is exactly what Panel itself does to invalidate them.
 */
@Mixin(Panel.class)
public interface PanelAccessor {
    @Accessor(value = "contentHeight", remap = false)
    void microdaery$setContentHeight(int value);

    @Accessor(value = "contentWidth", remap = false)
    void microdaery$setContentWidth(int value);
}
