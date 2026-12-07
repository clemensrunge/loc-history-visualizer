package dev.lochistory.ui;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RiderProjectDirectoryTest {
    @Test void usesSolutionFolderForRiderProjectDirectories() {
        Path solution = Path.of("Unreal Projects", "Game").toAbsolutePath();
        assertEquals(solution, LocHistoryPanel.projectDirectory(solution.resolve(".idea/.idea.Game.dir")));
        assertEquals(solution, LocHistoryPanel.projectDirectory(solution));
    }
}
