package dev.lochistory.ui;

import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

class ExclusionSettingsTest {
    @Test void exclusionsSurviveWritingAndReading() {
        Set<String> directories = Set.of("Game/Content", "Docs/With Spaces", "Ünïcode/Ordner");
        Set<String> extensions = Set.of("txt", "", "md");
        Set<String> readDirectories = new TreeSet<>();
        Set<String> readExtensions = new TreeSet<>();
        ExclusionSettings.read(ExclusionSettings.write(directories, extensions), readDirectories, readExtensions);
        assertEquals(directories, readDirectories);
        assertEquals(extensions, readExtensions);
    }

    @Test void missingOrUnknownSettingsExcludeNothing() {
        Set<String> directories = new TreeSet<>();
        Set<String> extensions = new TreeSet<>();
        ExclusionSettings.read(null, directories, extensions);
        ExclusionSettings.read("", directories, extensions);
        ExclusionSettings.read("future:thing\ndirectory:\n", directories, extensions);
        assertTrue(directories.isEmpty());
        assertTrue(extensions.isEmpty());
        assertEquals("", ExclusionSettings.write(Set.of(), Set.of()));
    }
}
