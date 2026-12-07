package com.parallelc.mixflipmod.hook;

import android.view.DisplayCutout;
import android.view.WindowInsets;
import android.view.WindowManager;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

final class PipCutoutInsets {
    private PipCutoutInsets() {
    }

    static boolean shouldStrip(boolean enabled, boolean folded, int displayId,
            int windowType, boolean pinnedTask, int displayWidth, int displayHeight) {
        // OS4 把外屏分配为 displayId=1；改用合盖状态与显示几何判定，不再硬编码默认屏。
        return enabled && folded && displayId >= 0 && pinnedTask
                && windowType >= WindowManager.LayoutParams.TYPE_BASE_APPLICATION
                && windowType <= WindowManager.LayoutParams.TYPE_DRAWN_APPLICATION
                && isCoverDisplay(displayWidth, displayHeight);
    }

    /** 外屏近似方形，内屏细长；用几何判定而非硬编码 displayId。 */
    static boolean isCoverDisplay(int displayWidth, int displayHeight) {
        return displayWidth > 0 && displayHeight > 0
                && Math.min(displayWidth, displayHeight)
                / (float) Math.max(displayWidth, displayHeight) > 0.7f;
    }

    static Object withoutCutout(Object original) throws ReflectiveOperationException {
        if (original == null) {
            return null;
        }
        Access access = Access.INSTANCE;
        DisplayCutout cutout = (DisplayCutout) access.getCutout.invoke(original);
        int count = (int) access.sourceSize.invoke(original);
        boolean hasCutoutSource = false;
        int cutoutType = WindowInsets.Type.displayCutout();
        for (int index = 0; index < count; index++) {
            Object source = access.sourceAt.invoke(original, index);
            if ((int) access.getType.invoke(source) == cutoutType) {
                hasCutoutSource = true;
                break;
            }
        }
        if (!hasCutoutSource && cutout.getBoundingRects().isEmpty()
                && cutout.getSafeInsetLeft() == 0 && cutout.getSafeInsetTop() == 0
                && cutout.getSafeInsetRight() == 0 && cutout.getSafeInsetBottom() == 0
                && cutout.getWaterfallInsets().equals(android.graphics.Insets.NONE)) {
            return original;
        }
        Object copy = access.copyConstructor.newInstance(original, true);
        access.setCutout.invoke(copy, access.noCutout);
        for (int index = count - 1; index >= 0; index--) {
            Object source = access.sourceAt.invoke(copy, index);
            if ((int) access.getType.invoke(source) == cutoutType) {
                access.removeSourceAt.invoke(copy, index);
            }
        }
        return copy;
    }

    private static final class Access {
        static final Access INSTANCE = create();
        final Constructor<?> copyConstructor;
        final Method getCutout;
        final Method setCutout;
        final Method sourceSize;
        final Method sourceAt;
        final Method getType;
        final Method removeSourceAt;
        final Object noCutout;

        private Access() throws ReflectiveOperationException {
            Class<?> stateClass = Class.forName("android.view.InsetsState");
            Class<?> sourceClass = Class.forName("android.view.InsetsSource");
            copyConstructor = stateClass.getConstructor(stateClass, boolean.class);
            getCutout = stateClass.getMethod("getDisplayCutout");
            setCutout = stateClass.getMethod("setDisplayCutout", DisplayCutout.class);
            sourceSize = stateClass.getMethod("sourceSize");
            sourceAt = stateClass.getMethod("sourceAt", int.class);
            getType = sourceClass.getMethod("getType");
            removeSourceAt = stateClass.getMethod("removeSourceAt", int.class);
            noCutout = new DisplayCutout(android.graphics.Insets.NONE,
                    new android.graphics.Rect(), new android.graphics.Rect(),
                    new android.graphics.Rect(), new android.graphics.Rect());
        }

        private static Access create() {
            try {
                return new Access();
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("PIP cutout InsetsState API unavailable", e);
            }
        }
    }
}
