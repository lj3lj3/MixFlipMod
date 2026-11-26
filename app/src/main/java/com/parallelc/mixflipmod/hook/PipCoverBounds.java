package com.parallelc.mixflipmod.hook;

import android.graphics.Point;
import android.graphics.Rect;

final class PipCoverBounds {
    static final float MAX_SCALE = 2f;

    private PipCoverBounds() {
    }

    static boolean isCoverDisplay(Rect display) {
        return display != null && !display.isEmpty()
                && Math.min(display.width(), display.height())
                / (float) Math.max(display.width(), display.height()) > 0.7f;
    }

    static boolean isOversized(Rect pip, Rect display) {
        return pip != null && !pip.isEmpty() && display != null && !display.isEmpty()
                && (pip.width() > display.width() || pip.height() > display.height());
    }

    static boolean shouldDisableAutoStash(Rect pip, Rect display, boolean alreadyStashed) {
        return !alreadyStashed && isCoverDisplay(display) && isOversized(pip, display);
    }

    static void limitResizeBounds(Rect display, Rect pip, Point maxSize) {
        if (!isCoverDisplay(display) || !isOversized(pip, display)
                || maxSize == null || maxSize.x <= 0 || maxSize.y <= 0) {
            return;
        }
        int maxWidth = Math.min((int) (display.width() * MAX_SCALE), maxSize.x);
        int maxHeight = Math.min((int) (display.height() * MAX_SCALE), maxSize.y);
        float scale = Math.min(1f,
                Math.min(maxWidth / (float) pip.width(), maxHeight / (float) pip.height()));
        if (scale >= 1f) {
            return;
        }
        float centerX = pip.exactCenterX();
        float centerY = pip.exactCenterY();
        int width = Math.min(maxWidth, Math.max(1, Math.round(pip.width() * scale)));
        int height = Math.min(maxHeight, Math.max(1, Math.round(pip.height() * scale)));
        int left = Math.round(centerX - width / 2f);
        int top = Math.round(centerY - height / 2f);
        pip.set(left, top, left + width, top + height);
    }

    static void relaxMovementBounds(
            Rect display, Rect pip, Rect insets, int imeOffset, Rect movement) {
        if (!isCoverDisplay(display) || !isOversized(pip, display)
                || insets == null || insets.isEmpty() || movement == null) {
            return;
        }
        if (pip.width() > insets.width()) {
            movement.left = insets.right - pip.width();
            movement.right = insets.left;
        }
        int availableHeight = insets.height() - Math.max(imeOffset, 0);
        if (pip.height() > availableHeight) {
            movement.top = insets.bottom - Math.max(imeOffset, 0) - pip.height();
            movement.bottom = insets.top;
        }
    }
}
