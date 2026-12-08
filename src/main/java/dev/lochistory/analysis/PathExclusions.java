package dev.lochistory.analysis;

import java.util.Locale;
import java.util.Set;

/**
 * Folders and file types the user excluded. Analysis skips them before reading or counting anything, so
 * excluding a large folder, such as Unreal's Content with its text exports, also makes analysis faster.
 */
public record PathExclusions(Set<String> directories, Set<String> extensions) {
    public static final PathExclusions NONE = new PathExclusions(Set.of(), Set.of());

    public PathExclusions {
        directories = Set.copyOf(directories);
        extensions = Set.copyOf(extensions);
    }

    public boolean excludes(String path) {
        return extensions.contains(extensionOf(path)) || excludesDirectory(path);
    }

    /** True when the path is one of the excluded folders or lies inside one. */
    public boolean excludesDirectory(String path) {
        for (String directory : directories) {
            if (path.startsWith(directory)
                    && (path.length() == directory.length() || path.charAt(directory.length()) == '/')) return true;
        }
        return false;
    }

    /** True when this excludes everything {@code other} excludes, so its results need no new analysis. */
    public boolean excludesAllOf(PathExclusions other) {
        return extensions.containsAll(other.extensions)
                && other.directories.stream().allMatch(this::excludesDirectory);
    }

    /** The lower-case extension the user sees as the file type; dotfiles and trailing dots have none. */
    public static String extensionOf(String path) {
        int slash = path.lastIndexOf('/');
        int dot = path.lastIndexOf('.');
        if (dot <= slash + 1 || dot == path.length() - 1) return "";
        return path.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
