package com.parallelc.mixflipmod.hook;

import java.lang.ref.WeakReference;
import java.util.ArrayList;

final class PipInsetsOwners {
    private static final int MAX_ENTRIES = 64;
    private final ArrayList<Entry> entries = new ArrayList<>();

    synchronized void remember(Object insets, Object owner) {
        if (insets == null || owner == null) {
            return;
        }
        prune();
        for (int index = entries.size() - 1; index >= 0; index--) {
            if (entries.get(index).insets.get() == insets) {
                entries.remove(index);
                break;
            }
        }
        if (entries.size() == MAX_ENTRIES) {
            entries.remove(0);
        }
        entries.add(new Entry(insets, owner));
    }

    synchronized Object ownerOf(Object insets) {
        prune();
        for (int index = entries.size() - 1; index >= 0; index--) {
            Entry entry = entries.get(index);
            if (entry.insets.get() == insets) {
                return entry.owner.get();
            }
        }
        return null;
    }

    synchronized void inherit(Object original, Object copy) {
        Object owner = ownerOf(original);
        if (owner != null) {
            remember(copy, owner);
        }
    }

    synchronized void clear() {
        entries.clear();
    }

    private void prune() {
        for (int index = entries.size() - 1; index >= 0; index--) {
            Entry entry = entries.get(index);
            if (entry.insets.get() == null || entry.owner.get() == null) {
                entries.remove(index);
            }
        }
    }

    private static final class Entry {
        final WeakReference<Object> insets;
        final WeakReference<Object> owner;

        Entry(Object insets, Object owner) {
            this.insets = new WeakReference<>(insets);
            this.owner = new WeakReference<>(owner);
        }
    }
}
