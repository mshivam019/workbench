// Copyright Safzan Pirani. Licensed under Apache-2.0; see LICENSE and NOTICE.
// JNI binding for dev.pocket.workbench.ghostty.GhosttyTerminal over libghostty-vt.
// GhosttyTerminal.java is the spec. Every call arrives serialised by the Java caller.

#include <jni.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include <ghostty/vt.h>

// Mirrors of the Java constants (GhosttyTerminal, Screen).
enum {
    EVENT_BELL = 1,
    EVENT_TITLE = 1 << 1,
    EVENT_CLIPBOARD = 1 << 2,
    EVENT_NOTIFICATION = 1 << 3,
    EVENT_COLORS = 1 << 4,
};

enum {
    MODE_BRACKETED_PASTE = 1,
    MODE_APP_CURSOR_KEYS = 1 << 1,
    MODE_MOUSE_TRACKING = 1 << 2,
    MODE_ALT_SCREEN = 1 << 3,
    MODE_FOCUS_EVENTS = 1 << 4,
    MODE_SYNC_OUTPUT = 1 << 5,
};

enum {
    F_BOLD = 1,
    F_ITALIC = 1 << 1,
    F_FAINT = 1 << 2,
    F_UNDERLINE = 1 << 3,
    F_STRIKETHROUGH = 1 << 4,
    F_INVISIBLE = 1 << 5,
    F_BLINK = 1 << 6,
    F_WIDE = 1 << 7,
    F_SPACER = 1 << 8,
    F_HYPERLINK = 1 << 9,
    F_SELECTED = 1 << 10,
    F_UNDERLINE_STYLE_SHIFT = 12,
};

enum { CURSOR_BLOCK = 0, CURSOR_BAR = 1, CURSOR_UNDERLINE = 2, CURSOR_BLOCK_HOLLOW = 3 };

enum { KEY_DOWN = 0, KEY_UP = 1 };

// Ghostty draws faint text at half opacity (its faint-opacity default); the snapshot bakes that into fg.
#define FAINT_ALPHA 0x80u

// android.view.KeyEvent key codes and meta-state bits. Spelled out so the host build needs no NDK headers.
enum {
    AK_DPAD_UP = 19, AK_DPAD_DOWN = 20, AK_DPAD_LEFT = 21, AK_DPAD_RIGHT = 22, AK_DPAD_CENTER = 23,
    AK_0 = 7, AK_9 = 16, AK_A = 29, AK_Z = 54,
    AK_COMMA = 55, AK_PERIOD = 56, AK_ALT_LEFT = 57, AK_ALT_RIGHT = 58,
    AK_SHIFT_LEFT = 59, AK_SHIFT_RIGHT = 60, AK_TAB = 61, AK_SPACE = 62,
    AK_ENTER = 66, AK_DEL = 67, AK_GRAVE = 68, AK_MINUS = 69, AK_EQUALS = 70,
    AK_LEFT_BRACKET = 71, AK_RIGHT_BRACKET = 72, AK_BACKSLASH = 73, AK_SEMICOLON = 74,
    AK_APOSTROPHE = 75, AK_SLASH = 76, AK_MENU = 82, AK_PAGE_UP = 92, AK_PAGE_DOWN = 93,
    AK_ESCAPE = 111, AK_FORWARD_DEL = 112, AK_CTRL_LEFT = 113, AK_CTRL_RIGHT = 114,
    AK_CAPS_LOCK = 115, AK_SCROLL_LOCK = 116, AK_META_LEFT = 117, AK_META_RIGHT = 118,
    AK_SYSRQ = 120, AK_BREAK = 121, AK_MOVE_HOME = 122, AK_MOVE_END = 123, AK_INSERT = 124,
    AK_F1 = 131, AK_F12 = 142, AK_NUM_LOCK = 143, AK_NUMPAD_0 = 144, AK_NUMPAD_9 = 153,
    AK_NUMPAD_DIVIDE = 154, AK_NUMPAD_MULTIPLY = 155, AK_NUMPAD_SUBTRACT = 156, AK_NUMPAD_ADD = 157,
    AK_NUMPAD_DOT = 158, AK_NUMPAD_COMMA = 159, AK_NUMPAD_ENTER = 160, AK_NUMPAD_EQUALS = 161,
    AK_NUMPAD_LEFT_PAREN = 162, AK_NUMPAD_RIGHT_PAREN = 163,
};

enum {
    AM_SHIFT_ON = 0x1, AM_ALT_ON = 0x2, AM_ALT_RIGHT_ON = 0x20, AM_SHIFT_RIGHT_ON = 0x80,
    AM_CTRL_ON = 0x1000, AM_CTRL_RIGHT_ON = 0x4000, AM_META_ON = 0x10000, AM_META_RIGHT_ON = 0x40000,
    AM_CAPS_LOCK_ON = 0x100000, AM_NUM_LOCK_ON = 0x200000,
};

typedef struct {
    uint8_t *ptr;
    size_t len;
    size_t cap;
} Bytes;

typedef struct {
    GhosttyTerminal term;
    GhosttyRenderState render;
    GhosttyRenderStateRowIterator rowIter;
    GhosttyRenderStateRowCells cells;
    GhosttyKeyEncoder keyEncoder;
    GhosttyKeyEvent keyEvent;
    GhosttyMouseEncoder mouseEncoder;
    GhosttyMouseEvent mouseEvent;

    uint32_t cellWidthPx;
    uint32_t cellHeightPx;
    bool mouseButtonDown;

    Bytes replies;
    jint events;
    Bytes clipboard;
    bool hasClipboard;
    Bytes noteTitle;
    Bytes noteBody;
    bool hasNote;
    // Foreground, background and palette as of the last check, to raise EVENT_COLORS on OSC 4/10/11.
    GhosttyColorRgb colorPrint[258];

    // Snapshot scratch: one entry per cell, copied to the Java arrays in bulk.
    size_t cellCap;
    jint *cp;
    jint *fg;
    jint *bg;
    jint *ul;
    jint *flags;
    // Cells whose Screen.graphemes entry holds a String, so a later snapshot can null it.
    uint8_t *hasGrapheme;
    jweak lastGraphemes;
} Term;

static bool bytesAppend(Bytes *b, const uint8_t *data, size_t len) {
    if (b->len + len > b->cap) {
        size_t cap = b->cap ? b->cap * 2 : 256;
        while (cap < b->len + len) cap *= 2;
        uint8_t *p = realloc(b->ptr, cap);
        if (!p) return false;
        b->ptr = p;
        b->cap = cap;
    }
    memcpy(b->ptr + b->len, data, len);
    b->len += len;
    return true;
}

static void bytesSet(Bytes *b, const uint8_t *data, size_t len) {
    b->len = 0;
    bytesAppend(b, data, len);
}

static Term *fromHandle(jlong handle) {
    return (Term *)(intptr_t)handle;
}

static jint argb(GhosttyColorRgb c) {
    return (jint)(0xFF000000u | ((uint32_t)c.r << 16) | ((uint32_t)c.g << 8) | c.b);
}

static GhosttyColorRgb rgbOf(jint argbValue) {
    GhosttyColorRgb c = {(uint8_t)(argbValue >> 16), (uint8_t)(argbValue >> 8), (uint8_t)argbValue};
    return c;
}

// --- UTF conversions. JNI's "modified UTF-8" mangles supplementary characters, so strings cross as UTF-16.

static size_t utf8FromUtf16(const jchar *in, size_t n, uint8_t *out) {
    size_t o = 0;
    for (size_t i = 0; i < n; i++) {
        uint32_t c = in[i];
        if (c >= 0xD800 && c <= 0xDBFF && i + 1 < n && in[i + 1] >= 0xDC00 && in[i + 1] <= 0xDFFF) {
            c = 0x10000 + ((c - 0xD800) << 10) + (in[i + 1] - 0xDC00);
            i++;
        } else if (c >= 0xD800 && c <= 0xDFFF) {
            c = 0xFFFD;
        }
        if (c < 0x80) {
            out[o++] = (uint8_t)c;
        } else if (c < 0x800) {
            out[o++] = (uint8_t)(0xC0 | (c >> 6));
            out[o++] = (uint8_t)(0x80 | (c & 0x3F));
        } else if (c < 0x10000) {
            out[o++] = (uint8_t)(0xE0 | (c >> 12));
            out[o++] = (uint8_t)(0x80 | ((c >> 6) & 0x3F));
            out[o++] = (uint8_t)(0x80 | (c & 0x3F));
        } else {
            out[o++] = (uint8_t)(0xF0 | (c >> 18));
            out[o++] = (uint8_t)(0x80 | ((c >> 12) & 0x3F));
            out[o++] = (uint8_t)(0x80 | ((c >> 6) & 0x3F));
            out[o++] = (uint8_t)(0x80 | (c & 0x3F));
        }
    }
    return o;
}

// A Java string as malloc'd UTF-8 (caller frees); NULL for a null string or no memory.
static uint8_t *utf8Of(JNIEnv *env, jstring s, size_t *outLen) {
    *outLen = 0;
    if (!s) return NULL;
    jsize n = (*env)->GetStringLength(env, s);
    jchar *units = malloc((size_t)n * sizeof(jchar) + 1);
    uint8_t *out = malloc((size_t)n * 3 + 1);
    if (!units || !out) {
        free(units);
        free(out);
        return NULL;
    }
    (*env)->GetStringRegion(env, s, 0, n, units);
    *outLen = utf8FromUtf16(units, (size_t)n, out);
    free(units);
    return out;
}

static size_t appendUtf16(uint32_t c, jchar *out) {
    if (c > 0x10FFFF || (c >= 0xD800 && c <= 0xDFFF)) c = 0xFFFD;
    if (c < 0x10000) {
        out[0] = (jchar)c;
        return 1;
    }
    c -= 0x10000;
    out[0] = (jchar)(0xD800 + (c >> 10));
    out[1] = (jchar)(0xDC00 + (c & 0x3FF));
    return 2;
}

static jstring stringOfUtf8(JNIEnv *env, const uint8_t *s, size_t len) {
    jchar stack[256];
    jchar *units = len <= 256 ? stack : malloc(len * sizeof(jchar));
    if (!units) return NULL;
    size_t n = 0;
    for (size_t i = 0; i < len;) {
        uint8_t b = s[i];
        uint32_t c;
        size_t extra;
        if (b < 0x80) { c = b; extra = 0; }
        else if ((b & 0xE0) == 0xC0) { c = b & 0x1F; extra = 1; }
        else if ((b & 0xF0) == 0xE0) { c = b & 0x0F; extra = 2; }
        else if ((b & 0xF8) == 0xF0) { c = b & 0x07; extra = 3; }
        else { c = 0xFFFD; extra = 0; }
        i++;
        for (size_t k = 0; k < extra; k++, i++) {
            if (i >= len || (s[i] & 0xC0) != 0x80) {
                c = 0xFFFD;
                break;
            }
            c = (c << 6) | (s[i] & 0x3F);
        }
        n += appendUtf16(c, units + n);
    }
    jstring out = (*env)->NewString(env, units, (jsize)n);
    if (units != stack) free(units);
    return out;
}

static jbyteArray byteArrayOf(JNIEnv *env, const void *data, size_t len) {
    jbyteArray out = (*env)->NewByteArray(env, (jsize)len);
    if (out && len) (*env)->SetByteArrayRegion(env, out, 0, (jsize)len, (const jbyte *)data);
    return out;
}

// --- Terminal callbacks.

static void onWritePty(GhosttyTerminal t, void *userdata, const uint8_t *data, size_t len) {
    (void)t;
    bytesAppend(&((Term *)userdata)->replies, data, len);
}

static void onBell(GhosttyTerminal t, void *userdata) {
    (void)t;
    ((Term *)userdata)->events |= EVENT_BELL;
}

static void onTitleChanged(GhosttyTerminal t, void *userdata) {
    (void)t;
    ((Term *)userdata)->events |= EVENT_TITLE;
}

// OSC 52 and friends. Android has one clipboard, so every location lands in it.
static void onClipboardWrite(GhosttyTerminal t, void *userdata, const GhosttyClipboardWrite *write) {
    (void)t;
    Term *term = userdata;
    GhosttyClipboardWriteReply reply = GHOSTTY_INIT_SIZED(GhosttyClipboardWriteReply);
    reply.result = GHOSTTY_CLIPBOARD_WRITE_RESULT_UNSUPPORTED;
    for (size_t i = 0; i < write->contents_len; i++) {
        const GhosttyClipboardContent *c = &write->contents[i];
        if (c->mime.len >= 5 && memcmp(c->mime.ptr, "text/", 5) == 0) {
            bytesSet(&term->clipboard, c->data.ptr, c->data.len);
            term->hasClipboard = true;
            term->events |= EVENT_CLIPBOARD;
            reply.result = GHOSTTY_CLIPBOARD_WRITE_RESULT_SUCCESS;
            break;
        }
    }
    write->reply(write, &reply);
}

static void onDesktopNotification(GhosttyTerminal t, void *userdata, const GhosttyTerminalDesktopNotification *n) {
    (void)t;
    Term *term = userdata;
    bytesSet(&term->noteTitle, n->title.ptr, n->title.len);
    bytesSet(&term->noteBody, n->body.ptr, n->body.len);
    term->hasNote = true;
    term->events |= EVENT_NOTIFICATION;
}

// What Ghostty itself answers: DA1 "CSI ? 62 ; 22 c", DA2 "CSI > 1 ; 10 ; 0 c".
static bool onDeviceAttributes(GhosttyTerminal t, void *userdata, GhosttyDeviceAttributes *out) {
    (void)t;
    (void)userdata;
    out->primary.conformance_level = GHOSTTY_DA_CONFORMANCE_VT220;
    out->primary.features[0] = GHOSTTY_DA_FEATURE_ANSI_COLOR;
    out->primary.num_features = 1;
    out->secondary.device_type = GHOSTTY_DA_DEVICE_TYPE_VT220;
    out->secondary.firmware_version = 10;
    out->secondary.rom_cartridge = 0;
    out->tertiary.unit_id = 0;
    return true;
}

// XTWINOPS and mode 2048 size reports; silent until resize has given the cell size in pixels.
static bool onSize(GhosttyTerminal t, void *userdata, GhosttySizeReportSize *out) {
    Term *term = userdata;
    if (term->cellWidthPx == 0 || term->cellHeightPx == 0) return false;
    uint16_t cols = 0, rows = 0;
    ghostty_terminal_get(t, GHOSTTY_TERMINAL_DATA_COLS, &cols);
    ghostty_terminal_get(t, GHOSTTY_TERMINAL_DATA_ROWS, &rows);
    out->columns = cols;
    out->rows = rows;
    out->cell_width = term->cellWidthPx;
    out->cell_height = term->cellHeightPx;
    return true;
}

static void readColorPrint(Term *term, GhosttyColorRgb out[258]) {
    ghostty_terminal_get(term->term, GHOSTTY_TERMINAL_DATA_COLOR_FOREGROUND, &out[0]);
    ghostty_terminal_get(term->term, GHOSTTY_TERMINAL_DATA_COLOR_BACKGROUND, &out[1]);
    ghostty_terminal_get(term->term, GHOSTTY_TERMINAL_DATA_COLOR_PALETTE, &out[2]);
}

static bool modeOn(Term *term, GhosttyMode mode) {
    GhosttyTerminalModeConfig config = {.mode = mode, .value = false};
    return ghostty_terminal_get(term->term, GHOSTTY_TERMINAL_DATA_MODE, &config) == GHOSTTY_SUCCESS && config.value;
}

static bool viewportRef(Term *term, jint col, jint row, GhosttyGridRef *out) {
    if (col < 0 || row < 0) return false;
    GhosttyPoint p = {.tag = GHOSTTY_POINT_TAG_VIEWPORT};
    p.value.coordinate.x = (uint16_t)col;
    p.value.coordinate.y = (uint32_t)row;
    *out = (GhosttyGridRef)GHOSTTY_INIT_SIZED(GhosttyGridRef);
    return ghostty_terminal_grid_ref(term->term, p, out) == GHOSTTY_SUCCESS;
}

static void freeTerm(JNIEnv *env, Term *term) {
    ghostty_mouse_event_free(term->mouseEvent);
    ghostty_mouse_encoder_free(term->mouseEncoder);
    ghostty_key_event_free(term->keyEvent);
    ghostty_key_encoder_free(term->keyEncoder);
    ghostty_render_state_row_cells_free(term->cells);
    ghostty_render_state_row_iterator_free(term->rowIter);
    ghostty_render_state_free(term->render);
    ghostty_terminal_free(term->term);
    free(term->replies.ptr);
    free(term->clipboard.ptr);
    free(term->noteTitle.ptr);
    free(term->noteBody.ptr);
    free(term->cp);
    free(term->fg);
    free(term->bg);
    free(term->ul);
    free(term->flags);
    free(term->hasGrapheme);
    if (term->lastGraphemes) (*env)->DeleteWeakGlobalRef(env, term->lastGraphemes);
    free(term);
}

#define JNI_FN(name) Java_dev_pocket_workbench_ghostty_GhosttyTerminal_##name

JNIEXPORT jlong JNICALL JNI_FN(nativeCreate)(JNIEnv *env, jclass cls, jint cols, jint rows, jint scrollbackLines) {
    (void)cls;
    Term *term = calloc(1, sizeof(Term));
    if (!term) return 0;
    if (cols < 1) cols = 1;
    if (rows < 1) rows = 1;
    if (ghostty_terminal_new(NULL, &term->term, (uint16_t)cols, (uint16_t)rows) != GHOSTTY_SUCCESS ||
        ghostty_render_state_new(NULL, &term->render) != GHOSTTY_SUCCESS ||
        ghostty_render_state_row_iterator_new(NULL, &term->rowIter) != GHOSTTY_SUCCESS ||
        ghostty_render_state_row_cells_new(NULL, &term->cells) != GHOSTTY_SUCCESS ||
        ghostty_key_encoder_new(NULL, &term->keyEncoder) != GHOSTTY_SUCCESS ||
        ghostty_key_event_new(NULL, &term->keyEvent) != GHOSTTY_SUCCESS ||
        ghostty_mouse_encoder_new(NULL, &term->mouseEncoder) != GHOSTTY_SUCCESS ||
        ghostty_mouse_event_new(NULL, &term->mouseEvent) != GHOSTTY_SUCCESS) {
        freeTerm(env, term);
        return 0;
    }
    GhosttyTerminal t = term->term;
    ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_USERDATA, term);
    ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_WRITE_PTY, (const void *)&onWritePty);
    ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_BELL, (const void *)&onBell);
    ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_TITLE_CHANGED, (const void *)&onTitleChanged);
    ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_CLIPBOARD_WRITE, (const void *)&onClipboardWrite);
    ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_DESKTOP_NOTIFICATION, (const void *)&onDesktopNotification);
    ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_DEVICE_ATTRIBUTES, (const void *)&onDeviceAttributes);
    ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_SIZE, (const void *)&onSize);

    size_t scrollback = scrollbackLines > 0 ? (size_t)scrollbackLines : 0;
    ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_SCROLLBACK_MAX_LINES, &scrollback);
    static const char terminfo[] = "xterm-256color";
    GhosttyString name = {(const uint8_t *)terminfo, sizeof(terminfo) - 1};
    ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_TERMINFO_NAME, &name);

    // Readable defaults until the view calls setColors.
    GhosttyColorRgb fg = {0xFF, 0xFF, 0xFF}, bg = {0, 0, 0};
    ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_COLOR_FOREGROUND, &fg);
    ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_COLOR_BACKGROUND, &bg);
    readColorPrint(term, term->colorPrint);
    return (jlong)(intptr_t)term;
}

JNIEXPORT void JNICALL JNI_FN(nativeFree)(JNIEnv *env, jclass cls, jlong handle) {
    (void)cls;
    freeTerm(env, fromHandle(handle));
}

JNIEXPORT void JNICALL JNI_FN(nativeWrite)(JNIEnv *env, jclass cls, jlong handle, jbyteArray data, jint offset, jint length) {
    (void)cls;
    Term *term = fromHandle(handle);
    jsize size = (*env)->GetArrayLength(env, data);
    if (offset < 0 || length < 0 || offset > size - length) {
        jclass ex = (*env)->FindClass(env, "java/lang/ArrayIndexOutOfBoundsException");
        if (ex) (*env)->ThrowNew(env, ex, "write range outside the array");
        return;
    }
    uint8_t buf[16384];
    while (length > 0) {
        jint n = length < (jint)sizeof(buf) ? length : (jint)sizeof(buf);
        (*env)->GetByteArrayRegion(env, data, offset, n, (jbyte *)buf);
        ghostty_terminal_vt_write(term->term, buf, (size_t)n);
        offset += n;
        length -= n;
    }
    GhosttyColorRgb now[258];
    readColorPrint(term, now);
    if (memcmp(now, term->colorPrint, sizeof(now)) != 0) {
        memcpy(term->colorPrint, now, sizeof(now));
        term->events |= EVENT_COLORS;
    }
}

JNIEXPORT jbyteArray JNICALL JNI_FN(nativeTakeReplies)(JNIEnv *env, jclass cls, jlong handle) {
    (void)cls;
    Term *term = fromHandle(handle);
    if (term->replies.len == 0) return NULL;
    jbyteArray out = byteArrayOf(env, term->replies.ptr, term->replies.len);
    term->replies.len = 0;
    return out;
}

JNIEXPORT void JNICALL JNI_FN(nativeResize)(JNIEnv *env, jclass cls, jlong handle, jint cols, jint rows, jint cellWidthPx, jint cellHeightPx) {
    (void)env;
    (void)cls;
    Term *term = fromHandle(handle);
    if (cols < 1) cols = 1;
    if (rows < 1) rows = 1;
    term->cellWidthPx = cellWidthPx > 0 ? (uint32_t)cellWidthPx : 0;
    term->cellHeightPx = cellHeightPx > 0 ? (uint32_t)cellHeightPx : 0;
    ghostty_terminal_resize(term->term, (uint16_t)cols, (uint16_t)rows, term->cellWidthPx, term->cellHeightPx);
}

JNIEXPORT jint JNICALL JNI_FN(nativeCols)(JNIEnv *env, jclass cls, jlong handle) {
    (void)env;
    (void)cls;
    uint16_t v = 0;
    ghostty_terminal_get(fromHandle(handle)->term, GHOSTTY_TERMINAL_DATA_COLS, &v);
    return v;
}

JNIEXPORT jint JNICALL JNI_FN(nativeRows)(JNIEnv *env, jclass cls, jlong handle) {
    (void)env;
    (void)cls;
    uint16_t v = 0;
    ghostty_terminal_get(fromHandle(handle)->term, GHOSTTY_TERMINAL_DATA_ROWS, &v);
    return v;
}

// --- Snapshot.

static struct {
    bool ready;
    jmethodID ensure;
    jfieldID codepoints, graphemes, fg, bg, underlineColor, flags;
    jfieldID cursorCol, cursorRow, cursorVisible, cursorStyle, defaultFg, defaultBg, scrollbackRows, scrolledUp;
} S;

static bool screenIds(JNIEnv *env, jobject screen) {
    if (S.ready) return true;
    jclass c = (*env)->GetObjectClass(env, screen);
    S.ensure = (*env)->GetMethodID(env, c, "ensure", "(II)V");
    S.codepoints = (*env)->GetFieldID(env, c, "codepoints", "[I");
    S.graphemes = (*env)->GetFieldID(env, c, "graphemes", "[Ljava/lang/String;");
    S.fg = (*env)->GetFieldID(env, c, "fg", "[I");
    S.bg = (*env)->GetFieldID(env, c, "bg", "[I");
    S.underlineColor = (*env)->GetFieldID(env, c, "underlineColor", "[I");
    S.flags = (*env)->GetFieldID(env, c, "flags", "[I");
    S.cursorCol = (*env)->GetFieldID(env, c, "cursorCol", "I");
    S.cursorRow = (*env)->GetFieldID(env, c, "cursorRow", "I");
    S.cursorVisible = (*env)->GetFieldID(env, c, "cursorVisible", "Z");
    S.cursorStyle = (*env)->GetFieldID(env, c, "cursorStyle", "I");
    S.defaultFg = (*env)->GetFieldID(env, c, "defaultFg", "I");
    S.defaultBg = (*env)->GetFieldID(env, c, "defaultBg", "I");
    S.scrollbackRows = (*env)->GetFieldID(env, c, "scrollbackRows", "I");
    S.scrolledUp = (*env)->GetFieldID(env, c, "scrolledUp", "I");
    (*env)->DeleteLocalRef(env, c);
    if ((*env)->ExceptionCheck(env)) return false;
    S.ready = true;
    return true;
}

static bool ensureCells(Term *term, size_t n) {
    if (n <= term->cellCap) return true;
    jint **arrays[] = {&term->cp, &term->fg, &term->bg, &term->ul, &term->flags};
    for (size_t i = 0; i < sizeof(arrays) / sizeof(arrays[0]); i++) {
        jint *p = realloc(*arrays[i], n * sizeof(jint));
        if (!p) return false;
        *arrays[i] = p;
    }
    uint8_t *g = realloc(term->hasGrapheme, n);
    if (!g) return false;
    memset(g + term->cellCap, 0, n - term->cellCap);
    term->hasGrapheme = g;
    term->cellCap = n;
    return true;
}

static uint32_t styleColor(const GhosttyStyleColor *c, const GhosttyColorRgb *palette, bool bright, bool *set) {
    switch (c->tag) {
        case GHOSTTY_STYLE_COLOR_PALETTE: {
            unsigned idx = c->value.palette;
            if (bright && idx < 8) idx += 8;
            *set = true;
            return (uint32_t)argb(palette[idx]);
        }
        case GHOSTTY_STYLE_COLOR_RGB:
            *set = true;
            return (uint32_t)argb(c->value.rgb);
        default:
            *set = false;
            return 0;
    }
}

static int cursorStyleOf(GhosttyRenderStateCursorVisualStyle s) {
    switch (s) {
        case GHOSTTY_RENDER_STATE_CURSOR_VISUAL_STYLE_BAR: return CURSOR_BAR;
        case GHOSTTY_RENDER_STATE_CURSOR_VISUAL_STYLE_UNDERLINE: return CURSOR_UNDERLINE;
        case GHOSTTY_RENDER_STATE_CURSOR_VISUAL_STYLE_BLOCK_HOLLOW: return CURSOR_BLOCK_HOLLOW;
        default: return CURSOR_BLOCK;
    }
}

static void setIntArray(JNIEnv *env, jobject screen, jfieldID field, const jint *src, jsize n) {
    jintArray a = (*env)->GetObjectField(env, screen, field);
    (*env)->SetIntArrayRegion(env, a, 0, n, src);
    (*env)->DeleteLocalRef(env, a);
}

JNIEXPORT void JNICALL JNI_FN(nativeSnapshot)(JNIEnv *env, jclass cls, jlong handle, jobject screen) {
    (void)cls;
    Term *term = fromHandle(handle);
    if (!screenIds(env, screen)) return;
    if (ghostty_render_state_update(term->render, term->term) != GHOSTTY_SUCCESS) return;

    uint16_t cols = 0, rows = 0;
    ghostty_render_state_get(term->render, GHOSTTY_RENDER_STATE_DATA_COLS, &cols);
    ghostty_render_state_get(term->render, GHOSTTY_RENDER_STATE_DATA_ROWS, &rows);
    GhosttyRenderStateColors colors = GHOSTTY_INIT_SIZED(GhosttyRenderStateColors);
    ghostty_render_state_get(term->render, GHOSTTY_RENDER_STATE_DATA_COLORS, &colors);
    GhosttyRenderStateCursor cursor = GHOSTTY_INIT_SIZED(GhosttyRenderStateCursor);
    ghostty_render_state_get(term->render, GHOSTTY_RENDER_STATE_DATA_CURSOR, &cursor);

    (*env)->CallVoidMethod(env, screen, S.ensure, (jint)cols, (jint)rows);
    if ((*env)->ExceptionCheck(env)) return;
    size_t n = (size_t)cols * rows;
    if (!ensureCells(term, n)) return;

    // A graphemes array this terminal did not fill last time may hold anyone's Strings: clear it once.
    jobjectArray graphemes = (*env)->GetObjectField(env, screen, S.graphemes);
    if (!term->lastGraphemes || !(*env)->IsSameObject(env, term->lastGraphemes, graphemes)) {
        jsize len = (*env)->GetArrayLength(env, graphemes);
        for (jsize i = 0; i < len; i++) (*env)->SetObjectArrayElement(env, graphemes, i, NULL);
        memset(term->hasGrapheme, 0, term->cellCap);
        if (term->lastGraphemes) (*env)->DeleteWeakGlobalRef(env, term->lastGraphemes);
        term->lastGraphemes = (*env)->NewWeakGlobalRef(env, graphemes);
    }

    const jint defFg = argb(colors.foreground);
    const jint defBg = argb(colors.background);
    uint32_t cpStack[16];
    uint32_t *cpBuf = cpStack;
    uint32_t cpBufCap = 16;
    jchar unitStack[34];

    if (ghostty_render_state_get(term->render, GHOSTTY_RENDER_STATE_DATA_ROW_ITERATOR, &term->rowIter) != GHOSTTY_SUCCESS) {
        (*env)->DeleteLocalRef(env, graphemes);
        return;
    }
    size_t y = 0;
    while (y < rows && ghostty_render_state_row_iterator_next(term->rowIter)) {
        GhosttyRenderStateRowSelection sel = GHOSTTY_INIT_SIZED(GhosttyRenderStateRowSelection);
        bool hasSel = ghostty_render_state_row_get(term->rowIter, GHOSTTY_RENDER_STATE_ROW_DATA_SELECTION, &sel) == GHOSTTY_SUCCESS;
        bool hasCells = ghostty_render_state_row_get(term->rowIter, GHOSTTY_RENDER_STATE_ROW_DATA_CELLS, &term->cells) == GHOSTTY_SUCCESS;
        size_t x = 0;
        while (hasCells && x < cols && ghostty_render_state_row_cells_next(term->cells)) {
            size_t i = y * cols + x;
            jint flags = 0;

            GhosttyCell raw = 0;
            ghostty_render_state_row_cells_get(term->cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_RAW, &raw);
            GhosttyCellWide wide = GHOSTTY_CELL_WIDE_NARROW;
            ghostty_cell_get(raw, GHOSTTY_CELL_DATA_WIDE, &wide);
            if (wide == GHOSTTY_CELL_WIDE_WIDE) flags |= F_WIDE;
            else if (wide == GHOSTTY_CELL_WIDE_SPACER_TAIL) flags |= F_SPACER;
            bool link = false;
            ghostty_cell_get(raw, GHOSTTY_CELL_DATA_HAS_HYPERLINK, &link);
            if (link) flags |= F_HYPERLINK;
            if (hasSel && x >= sel.start_x && x <= sel.end_x) flags |= F_SELECTED;

            GhosttyStyle style = GHOSTTY_INIT_SIZED(GhosttyStyle);
            bool styled = false;
            ghostty_render_state_row_cells_get(term->cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_HAS_STYLING, &styled);
            if (styled) ghostty_render_state_row_cells_get(term->cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_STYLE, &style);

            bool set = false;
            uint32_t fg = styleColor(&style.fg_color, colors.palette, style.bold, &set);
            if (!set) fg = (uint32_t)defFg;
            GhosttyColorRgb bgRgb;
            uint32_t bg = ghostty_render_state_row_cells_get(term->cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_BG_COLOR, &bgRgb) == GHOSTTY_SUCCESS
                ? (uint32_t)argb(bgRgb) : (uint32_t)defBg;
            uint32_t ul = styleColor(&style.underline_color, colors.palette, false, &set);

            if (style.bold) flags |= F_BOLD;
            if (style.italic) flags |= F_ITALIC;
            if (style.faint) flags |= F_FAINT;
            if (style.strikethrough) flags |= F_STRIKETHROUGH;
            if (style.blink) flags |= F_BLINK;
            if (style.underline > 0 && style.underline <= GHOSTTY_SGR_UNDERLINE_DASHED) {
                flags |= F_UNDERLINE | (style.underline << F_UNDERLINE_STYLE_SHIFT);
            }
            if (style.inverse) {
                uint32_t t = fg;
                fg = bg;
                bg = t;
            }
            if (style.invisible) {
                flags |= F_INVISIBLE;
                fg = bg;
            }
            if (style.faint) fg = (fg & 0x00FFFFFFu) | (FAINT_ALPHA << 24);

            uint32_t len = 0;
            if (!(flags & F_SPACER)) {
                ghostty_render_state_row_cells_get(term->cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_LEN, &len);
            }
            if (len > cpBufCap) {
                uint32_t *p = malloc(len * sizeof(uint32_t));
                if (p) {
                    if (cpBuf != cpStack) free(cpBuf);
                    cpBuf = p;
                    cpBufCap = len;
                } else {
                    len = 0;
                }
            }
            if (len > 0) ghostty_render_state_row_cells_get(term->cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_BUF, cpBuf);

            term->cp[i] = len > 0 ? (jint)cpBuf[0] : 0;
            term->fg[i] = (jint)fg;
            term->bg[i] = (jint)bg;
            term->ul[i] = (jint)ul;
            term->flags[i] = flags;

            if (len > 1) {
                jchar *units = len <= 16 ? unitStack : malloc(len * 2 * sizeof(jchar));
                if (units) {
                    size_t u = 0;
                    for (uint32_t k = 0; k < len; k++) u += appendUtf16(cpBuf[k], units + u);
                    jstring s = (*env)->NewString(env, units, (jsize)u);
                    (*env)->SetObjectArrayElement(env, graphemes, (jsize)i, s);
                    (*env)->DeleteLocalRef(env, s);
                    term->hasGrapheme[i] = 1;
                    if (units != unitStack) free(units);
                }
            } else if (term->hasGrapheme[i]) {
                (*env)->SetObjectArrayElement(env, graphemes, (jsize)i, NULL);
                term->hasGrapheme[i] = 0;
            }
            x++;
        }
        for (; x < cols; x++) {
            size_t i = y * cols + x;
            term->cp[i] = 0;
            term->fg[i] = defFg;
            term->bg[i] = defBg;
            term->ul[i] = 0;
            term->flags[i] = 0;
            if (term->hasGrapheme[i]) {
                (*env)->SetObjectArrayElement(env, graphemes, (jsize)i, NULL);
                term->hasGrapheme[i] = 0;
            }
        }
        y++;
    }
    if (cpBuf != cpStack) free(cpBuf);
    (*env)->DeleteLocalRef(env, graphemes);

    jsize filled = (jsize)(y * cols);
    setIntArray(env, screen, S.codepoints, term->cp, filled);
    setIntArray(env, screen, S.fg, term->fg, filled);
    setIntArray(env, screen, S.bg, term->bg, filled);
    setIntArray(env, screen, S.underlineColor, term->ul, filled);
    setIntArray(env, screen, S.flags, term->flags, filled);

    bool cursorShown = cursor.visible && cursor.viewport_has_value;
    (*env)->SetIntField(env, screen, S.cursorCol, cursor.viewport_has_value ? cursor.viewport_x : 0);
    (*env)->SetIntField(env, screen, S.cursorRow, cursor.viewport_has_value ? cursor.viewport_y : 0);
    (*env)->SetBooleanField(env, screen, S.cursorVisible, cursorShown ? JNI_TRUE : JNI_FALSE);
    (*env)->SetIntField(env, screen, S.cursorStyle, cursorStyleOf(cursor.visual_style));
    (*env)->SetIntField(env, screen, S.defaultFg, defFg);
    (*env)->SetIntField(env, screen, S.defaultBg, defBg);

    GhosttyTerminalScrollbar bar = {0};
    ghostty_terminal_get(term->term, GHOSTTY_TERMINAL_DATA_SCROLLBAR, &bar);
    uint64_t history = bar.total > bar.len ? bar.total - bar.len : 0;
    uint64_t up = history > bar.offset ? history - bar.offset : 0;
    (*env)->SetIntField(env, screen, S.scrollbackRows, (jint)history);
    (*env)->SetIntField(env, screen, S.scrolledUp, (jint)up);
}

// --- Scrolling, events, state.

JNIEXPORT void JNICALL JNI_FN(nativeScroll)(JNIEnv *env, jclass cls, jlong handle, jint deltaRows) {
    (void)env;
    (void)cls;
    GhosttyTerminalScrollViewport s = {.tag = GHOSTTY_SCROLL_VIEWPORT_DELTA};
    s.value.delta = deltaRows;
    ghostty_terminal_scroll_viewport(fromHandle(handle)->term, s);
}

JNIEXPORT void JNICALL JNI_FN(nativeScrollToBottom)(JNIEnv *env, jclass cls, jlong handle) {
    (void)env;
    (void)cls;
    GhosttyTerminalScrollViewport s = {.tag = GHOSTTY_SCROLL_VIEWPORT_BOTTOM};
    ghostty_terminal_scroll_viewport(fromHandle(handle)->term, s);
}

JNIEXPORT jint JNICALL JNI_FN(nativeTakeEvents)(JNIEnv *env, jclass cls, jlong handle) {
    (void)env;
    (void)cls;
    Term *term = fromHandle(handle);
    jint e = term->events;
    term->events = 0;
    return e;
}

JNIEXPORT jstring JNICALL JNI_FN(nativeTitle)(JNIEnv *env, jclass cls, jlong handle) {
    (void)cls;
    GhosttyString s = {0};
    if (ghostty_terminal_get(fromHandle(handle)->term, GHOSTTY_TERMINAL_DATA_TITLE, &s) != GHOSTTY_SUCCESS || s.len == 0) return NULL;
    return stringOfUtf8(env, s.ptr, s.len);
}

JNIEXPORT jstring JNICALL JNI_FN(nativeTakeClipboard)(JNIEnv *env, jclass cls, jlong handle) {
    (void)cls;
    Term *term = fromHandle(handle);
    if (!term->hasClipboard) return NULL;
    term->hasClipboard = false;
    return stringOfUtf8(env, term->clipboard.ptr, term->clipboard.len);
}

JNIEXPORT jobjectArray JNICALL JNI_FN(nativeTakeNotification)(JNIEnv *env, jclass cls, jlong handle) {
    (void)cls;
    Term *term = fromHandle(handle);
    if (!term->hasNote) return NULL;
    term->hasNote = false;
    jclass stringClass = (*env)->FindClass(env, "java/lang/String");
    if (!stringClass) return NULL;
    jobjectArray out = (*env)->NewObjectArray(env, 2, stringClass, NULL);
    if (!out) return NULL;
    jstring title = stringOfUtf8(env, term->noteTitle.ptr, term->noteTitle.len);
    jstring body = stringOfUtf8(env, term->noteBody.ptr, term->noteBody.len);
    (*env)->SetObjectArrayElement(env, out, 0, title);
    (*env)->SetObjectArrayElement(env, out, 1, body);
    return out;
}

JNIEXPORT jint JNICALL JNI_FN(nativeModes)(JNIEnv *env, jclass cls, jlong handle) {
    (void)env;
    (void)cls;
    Term *term = fromHandle(handle);
    jint m = 0;
    if (modeOn(term, GHOSTTY_MODE_BRACKETED_PASTE)) m |= MODE_BRACKETED_PASTE;
    if (modeOn(term, GHOSTTY_MODE_DECCKM)) m |= MODE_APP_CURSOR_KEYS;
    bool tracking = false;
    if (ghostty_terminal_get(term->term, GHOSTTY_TERMINAL_DATA_MOUSE_TRACKING, &tracking) == GHOSTTY_SUCCESS && tracking) {
        m |= MODE_MOUSE_TRACKING;
    }
    GhosttyTerminalScreen active = GHOSTTY_TERMINAL_SCREEN_PRIMARY;
    if (ghostty_terminal_get(term->term, GHOSTTY_TERMINAL_DATA_ACTIVE_SCREEN, &active) == GHOSTTY_SUCCESS &&
        active == GHOSTTY_TERMINAL_SCREEN_ALTERNATE) {
        m |= MODE_ALT_SCREEN;
    }
    if (modeOn(term, GHOSTTY_MODE_FOCUS_EVENT)) m |= MODE_FOCUS_EVENTS;
    if (modeOn(term, GHOSTTY_MODE_SYNC_OUTPUT)) m |= MODE_SYNC_OUTPUT;
    return m;
}

// --- Input encoding.

static GhosttyKey keyOf(jint code) {
    if (code >= AK_A && code <= AK_Z) return (GhosttyKey)(GHOSTTY_KEY_A + (code - AK_A));
    if (code >= AK_0 && code <= AK_9) return (GhosttyKey)(GHOSTTY_KEY_DIGIT_0 + (code - AK_0));
    if (code >= AK_NUMPAD_0 && code <= AK_NUMPAD_9) return (GhosttyKey)(GHOSTTY_KEY_NUMPAD_0 + (code - AK_NUMPAD_0));
    if (code >= AK_F1 && code <= AK_F12) return (GhosttyKey)(GHOSTTY_KEY_F1 + (code - AK_F1));
    switch (code) {
        case AK_DPAD_UP: return GHOSTTY_KEY_ARROW_UP;
        case AK_DPAD_DOWN: return GHOSTTY_KEY_ARROW_DOWN;
        case AK_DPAD_LEFT: return GHOSTTY_KEY_ARROW_LEFT;
        case AK_DPAD_RIGHT: return GHOSTTY_KEY_ARROW_RIGHT;
        case AK_DPAD_CENTER: return GHOSTTY_KEY_ENTER;
        case AK_COMMA: return GHOSTTY_KEY_COMMA;
        case AK_PERIOD: return GHOSTTY_KEY_PERIOD;
        case AK_ALT_LEFT: return GHOSTTY_KEY_ALT_LEFT;
        case AK_ALT_RIGHT: return GHOSTTY_KEY_ALT_RIGHT;
        case AK_SHIFT_LEFT: return GHOSTTY_KEY_SHIFT_LEFT;
        case AK_SHIFT_RIGHT: return GHOSTTY_KEY_SHIFT_RIGHT;
        case AK_TAB: return GHOSTTY_KEY_TAB;
        case AK_SPACE: return GHOSTTY_KEY_SPACE;
        case AK_ENTER: return GHOSTTY_KEY_ENTER;
        case AK_DEL: return GHOSTTY_KEY_BACKSPACE;
        case AK_GRAVE: return GHOSTTY_KEY_BACKQUOTE;
        case AK_MINUS: return GHOSTTY_KEY_MINUS;
        case AK_EQUALS: return GHOSTTY_KEY_EQUAL;
        case AK_LEFT_BRACKET: return GHOSTTY_KEY_BRACKET_LEFT;
        case AK_RIGHT_BRACKET: return GHOSTTY_KEY_BRACKET_RIGHT;
        case AK_BACKSLASH: return GHOSTTY_KEY_BACKSLASH;
        case AK_SEMICOLON: return GHOSTTY_KEY_SEMICOLON;
        case AK_APOSTROPHE: return GHOSTTY_KEY_QUOTE;
        case AK_SLASH: return GHOSTTY_KEY_SLASH;
        case AK_MENU: return GHOSTTY_KEY_CONTEXT_MENU;
        case AK_PAGE_UP: return GHOSTTY_KEY_PAGE_UP;
        case AK_PAGE_DOWN: return GHOSTTY_KEY_PAGE_DOWN;
        case AK_ESCAPE: return GHOSTTY_KEY_ESCAPE;
        case AK_FORWARD_DEL: return GHOSTTY_KEY_DELETE;
        case AK_CTRL_LEFT: return GHOSTTY_KEY_CONTROL_LEFT;
        case AK_CTRL_RIGHT: return GHOSTTY_KEY_CONTROL_RIGHT;
        case AK_CAPS_LOCK: return GHOSTTY_KEY_CAPS_LOCK;
        case AK_SCROLL_LOCK: return GHOSTTY_KEY_SCROLL_LOCK;
        case AK_META_LEFT: return GHOSTTY_KEY_META_LEFT;
        case AK_META_RIGHT: return GHOSTTY_KEY_META_RIGHT;
        case AK_SYSRQ: return GHOSTTY_KEY_PRINT_SCREEN;
        case AK_BREAK: return GHOSTTY_KEY_PAUSE;
        case AK_MOVE_HOME: return GHOSTTY_KEY_HOME;
        case AK_MOVE_END: return GHOSTTY_KEY_END;
        case AK_INSERT: return GHOSTTY_KEY_INSERT;
        case AK_NUM_LOCK: return GHOSTTY_KEY_NUM_LOCK;
        case AK_NUMPAD_DIVIDE: return GHOSTTY_KEY_NUMPAD_DIVIDE;
        case AK_NUMPAD_MULTIPLY: return GHOSTTY_KEY_NUMPAD_MULTIPLY;
        case AK_NUMPAD_SUBTRACT: return GHOSTTY_KEY_NUMPAD_SUBTRACT;
        case AK_NUMPAD_ADD: return GHOSTTY_KEY_NUMPAD_ADD;
        case AK_NUMPAD_DOT: return GHOSTTY_KEY_NUMPAD_DECIMAL;
        case AK_NUMPAD_COMMA: return GHOSTTY_KEY_NUMPAD_COMMA;
        case AK_NUMPAD_ENTER: return GHOSTTY_KEY_NUMPAD_ENTER;
        case AK_NUMPAD_EQUALS: return GHOSTTY_KEY_NUMPAD_EQUAL;
        case AK_NUMPAD_LEFT_PAREN: return GHOSTTY_KEY_NUMPAD_PAREN_LEFT;
        case AK_NUMPAD_RIGHT_PAREN: return GHOSTTY_KEY_NUMPAD_PAREN_RIGHT;
        default: return GHOSTTY_KEY_UNIDENTIFIED;
    }
}

static GhosttyMods modsOf(jint meta) {
    GhosttyMods m = 0;
    if (meta & AM_SHIFT_ON) m |= GHOSTTY_MODS_SHIFT;
    if (meta & AM_SHIFT_RIGHT_ON) m |= GHOSTTY_MODS_SHIFT_SIDE;
    if (meta & AM_CTRL_ON) m |= GHOSTTY_MODS_CTRL;
    if (meta & AM_CTRL_RIGHT_ON) m |= GHOSTTY_MODS_CTRL_SIDE;
    if (meta & AM_ALT_ON) m |= GHOSTTY_MODS_ALT;
    if (meta & AM_ALT_RIGHT_ON) m |= GHOSTTY_MODS_ALT_SIDE;
    if (meta & AM_META_ON) m |= GHOSTTY_MODS_SUPER;
    if (meta & AM_META_RIGHT_ON) m |= GHOSTTY_MODS_SUPER_SIDE;
    if (meta & AM_CAPS_LOCK_ON) m |= GHOSTTY_MODS_CAPS_LOCK;
    if (meta & AM_NUM_LOCK_ON) m |= GHOSTTY_MODS_NUM_LOCK;
    return m;
}

// The encoder wants the key's printable text only; control characters come from the key and mods.
static bool printable(const uint8_t *s, size_t len) {
    for (size_t i = 0; i < len; i++) {
        if (s[i] < 0x20 || s[i] == 0x7F) return false;
    }
    return len > 0;
}

JNIEXPORT jbyteArray JNICALL JNI_FN(nativeEncodeKey)(JNIEnv *env, jclass cls, jlong handle, jint keyCode, jint action,
                                                     jint metaState, jint unshiftedCodepoint, jstring text) {
    (void)cls;
    Term *term = fromHandle(handle);
    if (action != KEY_DOWN && action != KEY_UP) return NULL;
    GhosttyKey key = keyOf(keyCode);
    size_t textLen = 0;
    uint8_t *utf8 = utf8Of(env, text, &textLen);
    bool hasText = utf8 && printable(utf8, textLen);
    if (key == GHOSTTY_KEY_UNIDENTIFIED && !hasText) {
        free(utf8);
        return NULL;
    }
    GhosttyMods mods = modsOf(metaState);

    ghostty_key_encoder_setopt_from_terminal(term->keyEncoder, term->term);
    GhosttyKeyEvent ev = term->keyEvent;
    ghostty_key_event_set_action(ev, action == KEY_DOWN ? GHOSTTY_KEY_ACTION_PRESS : GHOSTTY_KEY_ACTION_RELEASE);
    ghostty_key_event_set_key(ev, key);
    ghostty_key_event_set_mods(ev, mods);
    // Shift that produced the text is spent on it (kitty reports "A", not shift+a).
    ghostty_key_event_set_consumed_mods(ev, hasText ? (GhosttyMods)(mods & GHOSTTY_MODS_SHIFT) : 0);
    ghostty_key_event_set_composing(ev, false);
    ghostty_key_event_set_unshifted_codepoint(ev, unshiftedCodepoint > 0 ? (uint32_t)unshiftedCodepoint : 0);
    ghostty_key_event_set_utf8(ev, hasText ? (const char *)utf8 : NULL, hasText ? textLen : 0);

    char stack[128];
    char *buf = stack;
    size_t written = 0;
    GhosttyResult r = ghostty_key_encoder_encode(term->keyEncoder, ev, buf, sizeof(stack), &written);
    if (r == GHOSTTY_OUT_OF_SPACE) {
        buf = malloc(written);
        r = buf ? ghostty_key_encoder_encode(term->keyEncoder, ev, buf, written, &written) : GHOSTTY_OUT_OF_MEMORY;
    }
    ghostty_key_event_set_utf8(ev, NULL, 0);
    free(utf8);
    jbyteArray out = r == GHOSTTY_SUCCESS && written > 0 ? byteArrayOf(env, buf, written) : NULL;
    if (buf != stack) free(buf);
    return out;
}

JNIEXPORT jbyteArray JNICALL JNI_FN(nativeEncodeMouse)(JNIEnv *env, jclass cls, jlong handle, jint action, jint button,
                                                       jint col, jint row, jint metaState) {
    (void)cls;
    Term *term = fromHandle(handle);
    bool tracking = false;
    if (ghostty_terminal_get(term->term, GHOSTTY_TERMINAL_DATA_MOUSE_TRACKING, &tracking) != GHOSTTY_SUCCESS || !tracking) return NULL;
    if (action < GHOSTTY_MOUSE_ACTION_PRESS || action > GHOSTTY_MOUSE_ACTION_MOTION) return NULL;

    uint16_t cols = 0, rows = 0;
    ghostty_terminal_get(term->term, GHOSTTY_TERMINAL_DATA_COLS, &cols);
    ghostty_terminal_get(term->term, GHOSTTY_TERMINAL_DATA_ROWS, &rows);
    uint32_t cw = term->cellWidthPx ? term->cellWidthPx : 1;
    uint32_t ch = term->cellHeightPx ? term->cellHeightPx : 1;

    ghostty_mouse_encoder_setopt_from_terminal(term->mouseEncoder, term->term);
    GhosttyMouseEncoderSize size = GHOSTTY_INIT_SIZED(GhosttyMouseEncoderSize);
    size.screen_width = cols * cw;
    size.screen_height = rows * ch;
    size.cell_width = cw;
    size.cell_height = ch;
    ghostty_mouse_encoder_setopt(term->mouseEncoder, GHOSTTY_MOUSE_ENCODER_OPT_SIZE, &size);

    bool pointerButton = button >= GHOSTTY_MOUSE_BUTTON_LEFT && button <= GHOSTTY_MOUSE_BUTTON_MIDDLE;
    if (pointerButton && action == GHOSTTY_MOUSE_ACTION_PRESS) term->mouseButtonDown = true;
    if (pointerButton && action == GHOSTTY_MOUSE_ACTION_RELEASE) term->mouseButtonDown = false;
    ghostty_mouse_encoder_setopt(term->mouseEncoder, GHOSTTY_MOUSE_ENCODER_OPT_ANY_BUTTON_PRESSED, &term->mouseButtonDown);

    GhosttyMouseEvent ev = term->mouseEvent;
    ghostty_mouse_event_set_action(ev, (GhosttyMouseAction)action);
    if (button > GHOSTTY_MOUSE_BUTTON_UNKNOWN && button <= GHOSTTY_MOUSE_BUTTON_ELEVEN) {
        ghostty_mouse_event_set_button(ev, (GhosttyMouseButton)button);
    } else {
        ghostty_mouse_event_clear_button(ev);
    }
    ghostty_mouse_event_set_mods(ev, modsOf(metaState));
    GhosttyMousePosition pos = {(float)col * cw + cw / 2.0f, (float)row * ch + ch / 2.0f};
    ghostty_mouse_event_set_position(ev, pos);

    char buf[64];
    size_t written = 0;
    if (ghostty_mouse_encoder_encode(term->mouseEncoder, ev, buf, sizeof(buf), &written) != GHOSTTY_SUCCESS || written == 0) return NULL;
    return byteArrayOf(env, buf, written);
}

JNIEXPORT jbyteArray JNICALL JNI_FN(nativeEncodePaste)(JNIEnv *env, jclass cls, jlong handle, jstring text) {
    (void)cls;
    Term *term = fromHandle(handle);
    size_t len = 0;
    uint8_t *data = utf8Of(env, text, &len);
    if (!data) return (*env)->NewByteArray(env, 0);
    bool bracketed = modeOn(term, GHOSTTY_MODE_BRACKETED_PASTE);
    // The encoder rewrites its input in place, so size the output first from a copy.
    uint8_t *scratch = malloc(len + 1);
    size_t need = 0;
    if (scratch) {
        memcpy(scratch, data, len);
        ghostty_paste_encode((char *)scratch, len, bracketed, NULL, 0, &need);
        free(scratch);
    }
    char *out = malloc(need + 1);
    size_t written = 0;
    jbyteArray result;
    if (out && ghostty_paste_encode((char *)data, len, bracketed, out, need, &written) == GHOSTTY_SUCCESS) {
        result = byteArrayOf(env, out, written);
    } else {
        result = (*env)->NewByteArray(env, 0);
    }
    free(out);
    free(data);
    return result;
}

JNIEXPORT jbyteArray JNICALL JNI_FN(nativeEncodeFocus)(JNIEnv *env, jclass cls, jlong handle, jboolean gained) {
    (void)cls;
    if (!modeOn(fromHandle(handle), GHOSTTY_MODE_FOCUS_EVENT)) return NULL;
    char buf[16];
    size_t written = 0;
    if (ghostty_focus_encode(gained ? GHOSTTY_FOCUS_GAINED : GHOSTTY_FOCUS_LOST, buf, sizeof(buf), &written) != GHOSTTY_SUCCESS ||
        written == 0) {
        return NULL;
    }
    return byteArrayOf(env, buf, written);
}

// --- Links and selection.

JNIEXPORT jstring JNICALL JNI_FN(nativeHyperlinkAt)(JNIEnv *env, jclass cls, jlong handle, jint col, jint row) {
    (void)cls;
    GhosttyGridRef ref;
    if (!viewportRef(fromHandle(handle), col, row, &ref)) return NULL;
    size_t len = 0;
    GhosttyResult r = ghostty_grid_ref_hyperlink_uri(&ref, NULL, 0, &len);
    if ((r != GHOSTTY_OUT_OF_SPACE && r != GHOSTTY_SUCCESS) || len == 0) return NULL;
    uint8_t *buf = malloc(len);
    if (!buf) return NULL;
    jstring out = NULL;
    if (ghostty_grid_ref_hyperlink_uri(&ref, buf, len, &len) == GHOSTTY_SUCCESS && len > 0) out = stringOfUtf8(env, buf, len);
    free(buf);
    return out;
}

JNIEXPORT void JNICALL JNI_FN(nativeSelect)(JNIEnv *env, jclass cls, jlong handle, jint fromCol, jint fromRow, jint toCol, jint toRow) {
    (void)env;
    (void)cls;
    Term *term = fromHandle(handle);
    if (toRow < fromRow || (toRow == fromRow && toCol < fromCol)) {
        jint c = fromCol, r = fromRow;
        fromCol = toCol;
        fromRow = toRow;
        toCol = c;
        toRow = r;
    }
    GhosttySelection sel = GHOSTTY_INIT_SIZED(GhosttySelection);
    if (!viewportRef(term, fromCol, fromRow, &sel.start) || !viewportRef(term, toCol, toRow, &sel.end)) return;
    sel.rectangle = false;
    ghostty_terminal_set(term->term, GHOSTTY_TERMINAL_OPT_SELECTION, &sel);
}

JNIEXPORT jboolean JNICALL JNI_FN(nativeSelectWord)(JNIEnv *env, jclass cls, jlong handle, jint col, jint row) {
    (void)env;
    (void)cls;
    Term *term = fromHandle(handle);
    GhosttyTerminalSelectWordOptions options = GHOSTTY_INIT_SIZED(GhosttyTerminalSelectWordOptions);
    if (!viewportRef(term, col, row, &options.ref)) return JNI_FALSE;
    GhosttySelection sel = GHOSTTY_INIT_SIZED(GhosttySelection);
    if (ghostty_terminal_select_word(term->term, &options, &sel) != GHOSTTY_SUCCESS) return JNI_FALSE;
    return ghostty_terminal_set(term->term, GHOSTTY_TERMINAL_OPT_SELECTION, &sel) == GHOSTTY_SUCCESS ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL JNI_FN(nativeClearSelection)(JNIEnv *env, jclass cls, jlong handle) {
    (void)env;
    (void)cls;
    ghostty_terminal_set(fromHandle(handle)->term, GHOSTTY_TERMINAL_OPT_SELECTION, NULL);
}

JNIEXPORT jstring JNICALL JNI_FN(nativeSelectionText)(JNIEnv *env, jclass cls, jlong handle) {
    (void)cls;
    Term *term = fromHandle(handle);
    GhosttyTerminalSelectionFormatOptions options = GHOSTTY_INIT_SIZED(GhosttyTerminalSelectionFormatOptions);
    options.emit = GHOSTTY_FORMATTER_FORMAT_PLAIN;
    options.unwrap = true;
    options.trim = true;
    options.selection = NULL;
    size_t need = 0;
    GhosttyResult r = ghostty_terminal_selection_format_buf(term->term, options, NULL, 0, &need);
    if (r == GHOSTTY_SUCCESS) return (*env)->NewStringUTF(env, "");
    if (r != GHOSTTY_OUT_OF_SPACE) return NULL;
    uint8_t *buf = malloc(need);
    if (!buf) return NULL;
    size_t written = 0;
    jstring out = NULL;
    if (ghostty_terminal_selection_format_buf(term->term, options, buf, need, &written) == GHOSTTY_SUCCESS) {
        out = stringOfUtf8(env, buf, written);
    }
    free(buf);
    return out;
}

JNIEXPORT void JNICALL JNI_FN(nativeSetColors)(JNIEnv *env, jclass cls, jlong handle, jint foreground, jint background, jint cursor,
                                               jintArray ansi16) {
    (void)cls;
    Term *term = fromHandle(handle);
    GhosttyColorRgb fg = rgbOf(foreground), bg = rgbOf(background), cur = rgbOf(cursor);
    ghostty_terminal_set(term->term, GHOSTTY_TERMINAL_OPT_COLOR_FOREGROUND, &fg);
    ghostty_terminal_set(term->term, GHOSTTY_TERMINAL_OPT_COLOR_BACKGROUND, &bg);
    ghostty_terminal_set(term->term, GHOSTTY_TERMINAL_OPT_COLOR_CURSOR, &cur);
    GhosttyColorRgb palette[256];
    ghostty_color_palette_default(palette);
    jint ansi[16];
    jsize n = (*env)->GetArrayLength(env, ansi16);
    if (n > 16) n = 16;
    (*env)->GetIntArrayRegion(env, ansi16, 0, n, ansi);
    for (jsize i = 0; i < n; i++) palette[i] = rgbOf(ansi[i]);
    ghostty_terminal_set(term->term, GHOSTTY_TERMINAL_OPT_COLOR_PALETTE, palette);
    readColorPrint(term, term->colorPrint);
}
