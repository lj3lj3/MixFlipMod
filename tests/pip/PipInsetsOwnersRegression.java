package com.parallelc.mixflipmod.hook;

public final class PipInsetsOwnersRegression {
    private static int passed;

    private static void check(boolean condition, String name) {
        if (!condition) throw new AssertionError(name);
        passed++;
        System.out.println("PASS " + name);
    }

    private static final class EqualInsets {
        @Override
        public boolean equals(Object other) {
            return other instanceof EqualInsets;
        }

        @Override
        public int hashCode() {
            return 1;
        }
    }

    public static void main(String[] args) {
        PipInsetsOwners owners = new PipInsetsOwners();
        Object pipRoot = new Object();
        Object normalRoot = new Object();
        EqualInsets pipInsets = new EqualInsets();
        EqualInsets normalInsets = new EqualInsets();
        owners.remember(pipInsets, pipRoot);
        check(owners.ownerOf(pipInsets) == pipRoot, "PIP object retains its exact window owner");
        check(owners.ownerOf(normalInsets) == null, "equal normal Insets do not inherit PIP ownership");
        owners.remember(normalInsets, normalRoot);
        check(owners.ownerOf(pipInsets) == pipRoot && owners.ownerOf(normalInsets) == normalRoot,
                "equal Insets in separate windows remain independent");
        Object copied = new Object();
        owners.inherit(pipInsets, copied);
        check(owners.ownerOf(copied) == pipRoot, "copied Insets retain source window ownership");
        owners.inherit(copied, copied);
        check(owners.ownerOf(copied) == pipRoot, "same-object copy does not lose ownership");
        Object builder = new Object();
        Object built = new Object();
        owners.inherit(copied, builder);
        owners.inherit(builder, built);
        check(owners.ownerOf(built) == pipRoot, "builder copy chains retain PIP ownership");
        Object unrelated = new Object();
        owners.inherit(new Object(), unrelated);
        check(owners.ownerOf(unrelated) == null, "unregistered source does not tag normal output");
        owners.remember(copied, normalRoot);
        check(owners.ownerOf(copied) == normalRoot, "latest exact owner replaces an old association");
        owners.remember(null, pipRoot);
        owners.remember(new Object(), null);
        check(owners.ownerOf(null) == null, "null input and owner are ignored");
        owners.clear();
        check(owners.ownerOf(pipInsets) == null && owners.ownerOf(normalInsets) == null,
                "disabling the feature drops all window associations");
        Object[] insets = new Object[100];
        for (int i = 0; i < insets.length; i++) {
            insets[i] = new Object();
            owners.remember(insets[i], pipRoot);
        }
        check(owners.ownerOf(insets[35]) == null && owners.ownerOf(insets[36]) == pipRoot,
                "ownership cache is bounded to the newest 64 entries");
        check(owners.ownerOf(insets[99]) == pipRoot, "current Insets survive cache eviction");
        owners.remember(insets[36], pipRoot);
        owners.remember(new Object(), normalRoot);
        check(owners.ownerOf(insets[36]) == pipRoot && owners.ownerOf(insets[37]) == null,
                "refreshing a current object protects it from oldest-entry eviction");
        System.out.println("All " + passed + " Insets ownership checks passed");
    }
}
