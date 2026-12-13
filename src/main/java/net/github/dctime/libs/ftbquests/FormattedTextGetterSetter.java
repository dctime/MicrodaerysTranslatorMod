package net.github.dctime.libs.ftbquests;

import net.minecraft.network.chat.FormattedText;

public interface FormattedTextGetterSetter {
    public FormattedText[] getFormattedText();
    public void setTranslatedFormattedText(String text);

    /** Re-wraps the text (original + appended translation, if any) to {@code width} and resizes
     *  the field to match. No-op when the width is unchanged. */
    public void reflowToWidth(int width);
}
