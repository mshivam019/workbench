package dev.pocket.workbench;

import android.content.Context;
import android.content.res.AssetManager;
import android.graphics.Typeface;
import android.graphics.fonts.Font;
import android.graphics.fonts.FontFamily;
import java.io.IOException;

/** Keeps body metrics in JetBrains Mono, with bundled Nerd icons and Android Unicode fallback. */
final class TerminalFonts {
    private static Typeface typeface;

    private TerminalFonts() {}

    static synchronized Typeface get(Context context) {
        if (typeface == null) {
            AssetManager assets = context.getAssets();
            try {
                FontFamily body = new FontFamily.Builder(new Font.Builder(assets,
                    "fonts/jetbrainsmono-regular.ttf").build()).build();
                FontFamily symbols = new FontFamily.Builder(new Font.Builder(assets,
                    "fonts/SymbolsNerdFontMono-Regular.ttf").build()).build();
                typeface = new Typeface.CustomFallbackBuilder(body)
                    .addCustomFallback(symbols)
                    .setSystemFallback("monospace")
                    .build();
            } catch (IOException error) {
                throw new IllegalStateException("Cannot load bundled terminal fonts", error);
            }
        }
        return typeface;
    }
}
