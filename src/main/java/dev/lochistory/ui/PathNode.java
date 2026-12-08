package dev.lochistory.ui;

import dev.lochistory.model.CountingMetric;

/** A file or folder with its counts; {@code counted} is false for an excluded folder analysis skipped. */
record PathNode(String name, String path, boolean file, int loc, int rloc, int count, CountingMetric metric,
                boolean counted) {
    PathNode(String name, String path, boolean file, int loc, int rloc, int count, CountingMetric metric) {
        this(name, path, file, loc, rloc, count, metric, true);
    }

    int lines() {
        return count;
    }

    @Override
    public String toString() {
        if (!counted) return name + "  —  not counted";
        return name + "  —  " + String.format("%,d", lines()) + (" " + metric);
    }
}
