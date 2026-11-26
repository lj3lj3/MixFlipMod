package com.parallelc.mixflipmod.hook;

import android.graphics.Point;
import android.graphics.Rect;

public final class PipCoverBoundsRegression {
    private static int passed;

    private static void check(String name, Rect display, Rect pip, Rect insets,
            int imeOffset, Rect original, Rect expected) {
        Rect sourceInsets = new Rect(insets);
        Rect sourcePip = new Rect(pip);
        Rect actual = new Rect(original);
        PipCoverBounds.relaxMovementBounds(display, pip, insets, imeOffset, actual);
        if (!actual.equals(expected)) {
            throw new AssertionError(name + ": " + actual + " != " + expected);
        }
        if (!insets.equals(sourceInsets) || !pip.equals(sourcePip)) {
            throw new AssertionError(name + ": input bounds modified");
        }
        if (PipCoverBounds.isCoverDisplay(display) && PipCoverBounds.isOversized(pip, display)
                && !insets.isEmpty() && (actual.left > actual.right || actual.top > actual.bottom)) {
            throw new AssertionError(name + ": inverted movement interval");
        }
        passed++;
        System.out.println("PASS " + name);
    }

    private static void checkStash(String name, Rect pip, Rect display,
            boolean alreadyStashed, boolean expected) {
        Rect original = new Rect(pip);
        boolean actual = PipCoverBounds.shouldDisableAutoStash(pip, display, alreadyStashed);
        if (actual != expected || !pip.equals(original)) {
            throw new AssertionError(name + ": disable auto stash=" + actual);
        }
        passed++;
        System.out.println("PASS " + name);
    }

    private static void checkSize(String name, Rect display, Rect original,
            Point maximum, boolean shouldChange) {
        Rect actual = new Rect(original);
        Point originalMaximum = new Point(maximum);
        PipCoverBounds.limitResizeBounds(display, actual, maximum);
        if (shouldChange == actual.equals(original) || !maximum.equals(originalMaximum)) {
            throw new AssertionError(name + ": size limit=" + actual);
        }
        if (shouldChange) {
            if (actual.width() > Math.min(display.width() * 2, maximum.x)
                    || actual.height() > Math.min(display.height() * 2, maximum.y)
                    || actual.isEmpty()
                    || Math.abs(actual.exactCenterX() - original.exactCenterX()) > 0.51f
                    || Math.abs(actual.exactCenterY() - original.exactCenterY()) > 0.51f
                    || Math.abs((long) actual.width() * original.height()
                    - (long) actual.height() * original.width()) > original.width() + original.height()) {
                throw new AssertionError(name + ": center/aspect/maximum changed incorrectly " + actual);
            }
        }
        passed++;
        System.out.println("PASS " + name);
    }

    public static void main(String[] args) {
        Rect cover = new Rect(0, 0, 1208, 1392);
        Rect insets = new Rect(0, 116, 1208, 1392);
        check("130% width preserves vertical motion", cover,
                new Rect(-181, 200, 1389, 1084), insets, 0,
                new Rect(0, 116, 0, 508), new Rect(-362, 116, 0, 508));
        check("oversized height preserves horizontal motion", cover,
                new Rect(100, -89, 984, 1481), insets, 0,
                new Rect(0, 116, 324, 116), new Rect(0, -178, 324, 116));
        check("both oversized axes remain pannable", cover,
                new Rect(-302, -87, 1510, 1479), insets, 0,
                new Rect(0, 116, 0, 116), new Rect(-604, -174, 0, 116));
        check("normal PIP unchanged", cover,
                new Rect(200, 300, 1000, 750), insets, 0,
                new Rect(0, 116, 408, 942), new Rect(0, 116, 408, 942));
        check("exactly 100% unchanged", cover,
                new Rect(0, 300, 1208, 980), insets, 0,
                new Rect(0, 116, 0, 712), new Rect(0, 116, 0, 712));
        check("IME does not invert oversized interval", cover,
                new Rect(-181, 200, 1389, 1084), insets, 600,
                new Rect(0, 116, 0, -92), new Rect(-362, -92, 0, 116));
        check("normal PIP IME behavior unchanged", cover,
                new Rect(200, 300, 1000, 750), insets, 600,
                new Rect(0, 116, 408, 342), new Rect(0, 116, 408, 342));
        check("inner display unchanged even if oversized", new Rect(0, 0, 1224, 2912),
                new Rect(-100, 200, 1712, 1219), new Rect(0, 146, 1224, 2912), 0,
                new Rect(0, 146, 0, 1893), new Rect(0, 146, 0, 1893));
        check("landscape cover dimensions", new Rect(0, 0, 1392, 1208),
                new Rect(-209, 100, 1601, 1119), new Rect(0, 0, 1392, 1208), 0,
                new Rect(0, 0, 0, 189), new Rect(-418, 0, 0, 189));
        check("empty display ignored", new Rect(),
                new Rect(0, 0, 1570, 884), insets, 0,
                new Rect(1, 2, 3, 4), new Rect(1, 2, 3, 4));
        check("empty PIP ignored", cover, new Rect(), insets, 0,
                new Rect(1, 2, 3, 4), new Rect(1, 2, 3, 4));
        check("empty insets ignored", cover,
                new Rect(0, 0, 1570, 884), new Rect(), 0,
                new Rect(1, 2, 3, 4), new Rect(1, 2, 3, 4));
        check("nonzero display origin", new Rect(100, 50, 1308, 1442),
                new Rect(-81, 250, 1489, 1134), new Rect(100, 166, 1308, 1442), 0,
                new Rect(100, 166, 100, 558), new Rect(-262, 166, 100, 558));
        checkStash("natural 125% panning does not stash",
                new Rect(-193, 342, 1320, 1191), cover, false, true);
        checkStash("left pan endpoint does not stash",
                new Rect(-305, 342, 1208, 1191), cover, false, true);
        checkStash("right pan endpoint does not stash",
                new Rect(0, 342, 1513, 1191), cover, false, true);
        checkStash("beyond left does not stash",
                new Rect(-306, 342, 1207, 1191), cover, false, true);
        checkStash("beyond right does not stash",
                new Rect(1, 342, 1514, 1191), cover, false, true);
        checkStash("far left does not stash",
                new Rect(-1450, 342, 63, 1191), cover, false, true);
        checkStash("far right does not stash",
                new Rect(1150, 342, 2663, 1191), cover, false, true);
        checkStash("oversized portrait does not stash",
                new Rect(100, -400, 984, 1170), cover, false, true);
        checkStash("exactly 100% retains native stash",
                new Rect(1, 342, 1209, 1022), cover, false, false);
        checkStash("normal PIP retains native stash",
                new Rect(300, 342, 1100, 792), cover, false, false);
        checkStash("normal offscreen PIP retains native stash",
                new Rect(1100, 342, 1900, 792), cover, false, false);
        checkStash("inner display retains native stash",
                new Rect(-193, 342, 1620, 1191), new Rect(0, 0, 1224, 2912), false, false);
        checkStash("existing stash restoration remains native",
                new Rect(1098, 114, 2909, 1132), cover, true, false);
        checkStash("empty display ignored",
                new Rect(-193, 342, 1320, 1191), new Rect(), false, false);
        checkSize("observed pinch overshoot capped", cover, new Rect(-798, 85, 1701, 1489),
                new Point(2416, 1358), true);
        checkSize("125% release unchanged", cover, new Rect(-193, 342, 1320, 1191),
                new Point(2416, 1358), false);
        checkSize("normal release unchanged", cover, new Rect(0, 114, 906, 623),
                new Point(2416, 1358), false);
        checkSize("native stricter max honored", cover, new Rect(0, 100, 1700, 1056),
                new Point(1600, 900), true);
        checkSize("portrait overshoot capped", cover, new Rect(100, -600, 1653, 2160),
                new Point(1358, 2416), true);
        checkSize("200% release unchanged", cover, new Rect(-604, 50, 1812, 1408),
                new Point(2416, 1358), false);
        checkSize("above old 150% release unchanged", cover, new Rect(-400, 200, 1750, 1409),
                new Point(2416, 1358), false);
        checkSize("display 200% cap honored with larger native max", cover,
                new Rect(-1200, -900, 2200, 2100), new Point(4000, 4000), true);
        checkSize("inner overshoot unchanged", new Rect(0, 0, 1224, 2912),
                new Rect(-798, 85, 1701, 1489), new Point(2416, 1358), false);
        checkSize("uninitialized max ignored", cover, new Rect(-798, 85, 1701, 1489),
                new Point(), false);
        System.out.println("All " + passed + " PIP bounds checks passed");
    }
}
