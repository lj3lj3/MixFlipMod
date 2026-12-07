package com.parallelc.mixflipmod.hook;

import android.graphics.Insets;
import android.graphics.Rect;
import android.view.DisplayCutout;
import android.view.WindowInsets;
import android.view.WindowManager;

import java.lang.reflect.Method;

public final class PipCutoutInsetsRegression {
    private static final Class<?> STATE;
    private static final Class<?> SOURCE;
    private static int passed;

    static {
        try {
            STATE = Class.forName("android.view.InsetsState");
            SOURCE = Class.forName("android.view.InsetsSource");
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Object call(Object target, String name, Class<?>[] types, Object... args)
            throws Exception {
        Method method = target.getClass().getMethod(name, types);
        return method.invoke(target, args);
    }

    private static void check(boolean condition, String name) {
        if (!condition) {
            throw new AssertionError(name);
        }
        passed++;
        System.out.println("PASS " + name);
    }

    private static Object makeState(boolean physicalCutout, boolean cutoutSource)
            throws Exception {
        Object state = STATE.getConstructor().newInstance();
        Rect display = new Rect(0, 0, 1208, 1392);
        call(state, "setDisplayFrame", new Class<?>[]{Rect.class}, display);
        call(state, "setSeq", new Class<?>[]{int.class}, 73);
        if (physicalCutout) {
            DisplayCutout cutout = new DisplayCutout(Insets.of(398, 0, 0, 0),
                    new Rect(0, 0, 398, 728), new Rect(), new Rect(), new Rect());
            call(state, "setDisplayCutout", new Class<?>[]{DisplayCutout.class}, cutout);
        }
        if (cutoutSource) {
            addSource(state, 7, WindowInsets.Type.displayCutout(),
                    new Rect(0, 0, 398, 1392), display);
            addSource(state, 8, WindowInsets.Type.displayCutout(),
                    new Rect(0, 0, 1208, 1), display);
        }
        addSource(state, 3, WindowInsets.Type.statusBars(),
                new Rect(0, 0, 1208, 114), display);
        addSource(state, 4, WindowInsets.Type.navigationBars(),
                new Rect(0, 1340, 1208, 1392), display);
        addSource(state, 5, WindowInsets.Type.ime(),
                new Rect(0, 828, 1208, 1392), display);
        return state;
    }

    private static void addSource(Object state, int id, int type, Rect frame, Rect display)
            throws Exception {
        Object source = SOURCE.getConstructor(int.class, int.class).newInstance(id, type);
        call(source, "setFrame", new Class<?>[]{Rect.class}, frame);
        call(source, "setVisible", new Class<?>[]{boolean.class}, true);
        call(state, "addSource", new Class<?>[]{SOURCE}, source);
    }

    private static Object sourceOfType(Object state, int type) throws Exception {
        int count = (int) call(state, "sourceSize", new Class<?>[]{});
        for (int i = 0; i < count; i++) {
            Object source = call(state, "sourceAt", new Class<?>[]{int.class}, i);
            if ((int) call(source, "getType", new Class<?>[]{}) == type) {
                return source;
            }
        }
        return null;
    }

    private static DisplayCutout cutout(Object state) throws Exception {
        return (DisplayCutout) call(state, "getDisplayCutout", new Class<?>[]{});
    }

    private static void scopeChecks() {
        check(PipCutoutInsets.shouldStrip(true, true, 0, 1, true, 1208, 1392),
                "folded outer pinned application is targeted");
        check(PipCutoutInsets.shouldStrip(true, true, 0, 1, true, 1392, 1208),
                "rotated outer display is targeted");
        check(!PipCutoutInsets.shouldStrip(false, true, 0, 1, true, 1208, 1392),
                "disabled feature preserves native insets");
        check(!PipCutoutInsets.shouldStrip(true, false, 0, 1, true, 1208, 1392),
                "unfolded state preserves native insets");
        check(PipCutoutInsets.shouldStrip(true, true, 1, 1, true, 1208, 1392),
                "OS4 outer display id 1 is targeted");
        check(!PipCutoutInsets.shouldStrip(true, true, -1, 1, true, 1208, 1392),
                "invalid display is excluded");
        check(!PipCutoutInsets.shouldStrip(true, true, 0, 1, false, 1208, 1392),
                "normal and fullscreen tasks are excluded");
        check(!PipCutoutInsets.shouldStrip(true, true, 0, 2011, true, 1208, 1392),
                "IME window is excluded even with a task");
        check(!PipCutoutInsets.shouldStrip(true, true, 0, 2000, true, 1208, 1392),
                "status bar window is excluded");
        check(!PipCutoutInsets.shouldStrip(true, true, 0, 2001, true, 1208, 1392),
                "widget system window is excluded");
        check(!PipCutoutInsets.shouldStrip(true, true, 0, 1, true, 1224, 2912),
                "inner dimensions override stale folded state");
        check(!PipCutoutInsets.shouldStrip(true, true, 0, 1, true, 0, 0),
                "uninitialized display is excluded");
    }

    public static void main(String[] args) throws Exception {
        scopeChecks();
        Object original = makeState(true, true);
        Object snapshot = STATE.getConstructor(STATE, boolean.class).newInstance(original, true);
        check(cutout(original).getSafeInsetLeft() == 398,
                "real state contains captured 398px camera safe inset");
        Object cleaned = PipCutoutInsets.withoutCutout(original);
        check(cleaned != original, "cleaning uses a client-owned copy");
        check(cutout(cleaned).getSafeInsetLeft() == 0
                        && cutout(cleaned).getSafeInsetTop() == 0
                        && cutout(cleaned).getSafeInsetRight() == 0
                        && cutout(cleaned).getSafeInsetBottom() == 0,
                "copied state contains no camera safe insets");
        check(cutout(cleaned).getBoundingRects().isEmpty(),
                "copied physical cutout is empty");
        check(sourceOfType(cleaned, WindowInsets.Type.displayCutout()) == null,
                "all displayCutout sources removed");
        check(original.equals(snapshot), "shared display state is not modified");
        check(sourceOfType(cleaned, WindowInsets.Type.statusBars()).equals(
                        sourceOfType(original, WindowInsets.Type.statusBars())),
                "status bar source geometry unchanged");
        check(sourceOfType(cleaned, WindowInsets.Type.navigationBars()).equals(
                        sourceOfType(original, WindowInsets.Type.navigationBars())),
                "navigation source geometry unchanged");
        check(sourceOfType(cleaned, WindowInsets.Type.ime()).equals(
                        sourceOfType(original, WindowInsets.Type.ime())),
                "keyboard source geometry unchanged");
        check(call(cleaned, "getDisplayFrame", new Class<?>[]{}).equals(
                        call(original, "getDisplayFrame", new Class<?>[]{})),
                "display geometry unchanged");
        check(call(cleaned, "getSeq", new Class<?>[]{}).equals(
                        call(original, "getSeq", new Class<?>[]{})),
                "insets sequence unchanged");
        Object imeCopy = sourceOfType(cleaned, WindowInsets.Type.ime());
        call(imeCopy, "setVisible", new Class<?>[]{boolean.class}, false);
        check((boolean) call(sourceOfType(original, WindowInsets.Type.ime()),
                        "isVisible", new Class<?>[]{}),
                "source objects are deeply copied");
        check(PipCutoutInsets.withoutCutout(cleaned) == cleaned,
                "already cleaned state is reused");
        Object sourceOnly = makeState(false, true);
        check(sourceOfType(PipCutoutInsets.withoutCutout(sourceOnly),
                        WindowInsets.Type.displayCutout()) == null,
                "residual source is removed without physical cutout");
        Object physicalOnly = makeState(true, false);
        check(cutout(PipCutoutInsets.withoutCutout(physicalOnly)).getSafeInsetLeft() == 0,
                "physical cutout is removed without a source");
        Object noCutout = makeState(false, false);
        check(PipCutoutInsets.withoutCutout(noCutout) == noCutout,
                "native state without cutout is unchanged");
        check(PipCutoutInsets.withoutCutout(null) == null, "null state is safe");
        System.out.println("All " + passed + " PIP cutout checks passed");
    }
}
