package dev.pocket.workbench;

// Adapted from code by Safzan Pirani; see NOTICE.


/**
 * Termux TerminalView's rules for typed text, so the libghostty view types exactly what the Termux
 * one does: what Ctrl and Alt (from a keyboard or the toolbar's sticky keys) do to a code point,
 * and how an IME's committed text becomes bytes.
 */
final class TerminalInput {

    /** The toolbar's sticky modifiers. Reading one releases it unless it is locked. */
    interface Modifiers {
        boolean readControlKey();
        boolean readAltKey();
    }

    private static final int REPLACEMENT = 0xFFFD;

    private TerminalInput() {}

    /** Appends what one typed code point sends: Ctrl folds letters and symbols to control codes; Alt prefixes ESC. */
    static void codePoint(int codePoint, boolean ctrl, boolean alt, StringBuilder out) {
        if (ctrl) {
            if (codePoint >= 'a' && codePoint <= 'z') codePoint = codePoint - 'a' + 1;
            else if (codePoint >= 'A' && codePoint <= 'Z') codePoint = codePoint - 'A' + 1;
            else if (codePoint == ' ' || codePoint == '2') codePoint = 0;
            else if (codePoint == '[' || codePoint == '3') codePoint = 27;
            else if (codePoint == '\\' || codePoint == '4') codePoint = 28;
            else if (codePoint == ']' || codePoint == '5') codePoint = 29;
            else if (codePoint == '^' || codePoint == '6') codePoint = 30;
            // "Ctrl-/ sends 0x1f which is equivalent of Ctrl-_ since the days of VT102".
            else if (codePoint == '_' || codePoint == '7' || codePoint == '/') codePoint = 31;
            else if (codePoint == '8') codePoint = 127;
        }
        if (codePoint > Character.MAX_CODE_POINT || (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)) {
            codePoint = REPLACEMENT;
        }
        if (alt) out.append('\033');
        out.appendCodePoint(codePoint);
    }

    /**
     * Appends what an IME's committed text sends, reading the sticky modifiers once per code
     * point as TerminalView does. A newline is Enter (CR); other control characters arrive as
     * Ctrl chords (the Penti keyboard sends them that way). Returns whether any code point was a
     * control key or chord, after which Line mode must forget its composed line.
     */
    static boolean commit(CharSequence text, Modifiers modifiers, StringBuilder out) {
        boolean reset = false;
        int length = text.length();
        for (int i = 0; i < length; i++) {
            char first = text.charAt(i);
            int codePoint;
            if (Character.isHighSurrogate(first)) {
                codePoint = ++i < length ? Character.toCodePoint(first, text.charAt(i)) : REPLACEMENT;
            } else {
                codePoint = first;
            }
            boolean ctrlHeld = false;
            if (codePoint <= 31 && codePoint != 27) {
                if (codePoint == '\n') codePoint = '\r';
                ctrlHeld = true;
                switch (codePoint) {
                    case 31: codePoint = '_'; break;
                    case 30: codePoint = '^'; break;
                    case 29: codePoint = ']'; break;
                    case 28: codePoint = '\\'; break;
                    default: codePoint += 96; break;
                }
            }
            boolean ctrl = ctrlHeld || modifiers.readControlKey();
            if (ctrl || codePoint < 32) reset = true;
            boolean alt = modifiers.readAltKey();
            codePoint(codePoint, ctrl, alt, out);
        }
        return reset;
    }
}
