package dev.lochistory.ui;

import java.util.Set;

/**
 * A project's manual exclusions as text, kept in the IDE's per-project workspace settings so they survive
 * restarts and apply from the first analysis, which then skips the excluded files.
 */
final class ExclusionSettings {
    static final String KEY = "dev.lochistory.exclusions";
    private static final String DIRECTORY = "directory:";
    private static final String TYPE = "type:";

    private ExclusionSettings() {}

    static String write(Set<String> directories, Set<String> extensions) {
        StringBuilder text = new StringBuilder();
        directories.forEach(directory -> text.append(DIRECTORY).append(directory).append('\n'));
        // An empty type stands for files without an extension.
        extensions.forEach(extension -> text.append(TYPE).append(extension).append('\n'));
        return text.toString();
    }

    static void read(String text, Set<String> directories, Set<String> extensions) {
        if (text == null) return;
        for (String line : text.split("\n")) {
            if (line.startsWith(DIRECTORY) && line.length() > DIRECTORY.length()) {
                directories.add(line.substring(DIRECTORY.length()));
            } else if (line.startsWith(TYPE)) {
                extensions.add(line.substring(TYPE.length()));
            }
        }
    }
}
