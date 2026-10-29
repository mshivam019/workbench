package dev.pocket.workbench;

final class TerminalPalette {
    static final int FOREGROUND = 0xffe4e7ee;
    static final int BACKGROUND = 0xff000000;
    static final int CURSOR = 0xff82b1ff;
    static final int[] ANSI = {
        0xff18201d, 0xffdf8b81, 0xffa9d8be, 0xffdbc58a,
        0xff91b6d5, 0xffb5a0ce, 0xff8ec5c0, 0xffd2ddd6,
        0xff6b7d72, 0xfff0aaa0, 0xffbfebce, 0xffead9a9,
        0xffafcce5, 0xffd0bce6, 0xffafe2dc, 0xfff1f6f2
    };
    private TerminalPalette() {}
}
