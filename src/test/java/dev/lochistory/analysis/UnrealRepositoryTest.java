package dev.lochistory.analysis;

import dev.lochistory.model.CountingMetric;
import dev.lochistory.model.LocSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Layouts and file types found in Unreal Engine projects opened in Rider. */
class UnrealRepositoryTest {
    @TempDir Path repository;

    @Test void countsWholeRepositoryFromProjectSubdirectoryAndSkipsUnrealAssets() throws Exception {
        init();
        Path game = repository.resolve("Game");
        write("Game/Game.uproject", "{\n  \"FileVersion\": 3\n}\n");
        write("Game/Source/Game/Player.cpp", "// player\n#include \"Player.h\"\n\nvoid Move() {}\n");
        write("Game/Shaders/Glow.usf", "/* glow */\nfloat4 Main() : SV_Target { return 1; }\n");
        write("Game/Config/DefaultGame.ini", "; comment\n[/Script/Game]\nSpeed=3\n");
        write("Game/Build.bat", "@REM build\n:: note\necho build\n");
        write("Game/Content/Player.uasset", "text-looking asset is still skipped\n");
        write("Game/Content/Big.dat", "binary\0data\n");
        write("Game/Content/Lfs.txt", "version https://git-lfs.github.com/spec/v1\noid sha256:abc\nsize 3\n");
        write("Game/Intermediate/Build/Generated.cpp", "int generated;\n");
        write("Game/Plugins/Tool/Binaries/Notes.txt", "generated\n");
        write("Game/Saved/Logs/Game.log", "log\n");
        write("Game/Data/Forced.bin", "li\0ne\n"); // The diff attribute makes Git treat it as text.
        write("Game/Data/Table.csv", "a,b\n1,2\n");
        write(".gitattributes", "*.csv -diff\n*.bin diff\n");
        git("add", "-f", ".");
        git("commit", "-m", "base");
        Files.createDirectories(game.resolve(".idea/.idea.Game.dir/.idea"));

        // Rider passes a project folder below the repository root; counts must cover the whole repository.
        var analyzer = new LocHistoryAnalyzer(game.resolve(".idea/.idea.Game.dir"));
        LocSnapshot head = analyzer.snapshot("HEAD", false, AnalysisProgress.NONE);
        assertEquals(Set.of("Game/Game.uproject", "Game/Source/Game/Player.cpp", "Game/Shaders/Glow.usf",
                "Game/Config/DefaultGame.ini", "Game/Build.bat", "Game/Data/Forced.bin"),
                head.metricsByFile().keySet());
        assertEquals(4, head.linesFor("Game/Source/Game/Player.cpp", true, CountingMetric.LOC));
        assertEquals(2, head.linesFor("Game/Source/Game/Player.cpp", true, CountingMetric.RLOC));
        assertEquals(1, head.linesFor("Game/Shaders/Glow.usf", true, CountingMetric.RLOC));
        assertEquals(2, head.linesFor("Game/Config/DefaultGame.ini", true, CountingMetric.RLOC));
        assertEquals(1, head.linesFor("Game/Build.bat", true, CountingMetric.RLOC));
        assertEquals(1, head.linesFor("Game/Data/Forced.bin", true, CountingMetric.LOC));
        assertTrue(head.linesFor("Game/Source/Game/Player.cpp", true, CountingMetric.CLAUDE_TOKENS) > 0);

        Files.writeString(game.resolve("Source/Game/Player.cpp"), "void Move() {}\nvoid Jump() {}\n");
        write("Game/Source/Game/New.h", "#pragma once\n");
        write("Game/Intermediate/Untracked.cpp", "int x;\n");
        Files.delete(game.resolve("Build.bat"));
        LocSnapshot local = analyzer.workingTreeSnapshot(AnalysisProgress.NONE);
        assertEquals(Set.of("Game/Game.uproject", "Game/Source/Game/Player.cpp", "Game/Source/Game/New.h",
                "Game/Shaders/Glow.usf", "Game/Config/DefaultGame.ini", "Game/Data/Forced.bin"),
                local.metricsByFile().keySet());
        assertEquals(2, local.linesFor("Game/Source/Game/Player.cpp", true, CountingMetric.LOC));
        assertEquals(head.metricsByFile().get("Game/Shaders/Glow.usf"), local.metricsByFile().get("Game/Shaders/Glow.usf"));
    }

    @Test void incrementalHistoryMatchesFreshSnapshotsAcrossAddsEditsRenamesAndDeletes() throws Exception {
        init();
        write("Source/A.cpp", "int a;\n");
        write("Source/B.h", "// b\nint b;\n");
        commit("one");
        write("Source/A.cpp", "int a;\nint a2;\n");
        write("Source/C.cs", "class C {}\n");
        commit("two");
        git("mv", "Source/B.h", "Source/Renamed.h");
        Files.delete(repository.resolve("Source/C.cs"));
        write("Content/Map.umap", "skipped\n");
        commit("three");
        write("Source/Link.txt", "x\n");
        git("add", ".");
        git("rm", "--cached", "-q", "Source/A.cpp");
        git("commit", "-q", "-m", "four");

        var analyzer = new LocHistoryAnalyzer(repository, List.of());
        var history = analyzer.analyzeAll("HEAD", false, AnalysisProgress.NONE);
        assertEquals(4, history.snapshots().size());
        for (LocSnapshot incremental : history.snapshots()) {
            LocSnapshot fresh = new LocHistoryAnalyzer(repository, List.of())
                    .snapshot(incremental.commit().hash(), false, AnalysisProgress.NONE);
            assertEquals(fresh.metricsByFile(), incremental.metricsByFile(), incremental.commit().subject());
        }
        assertEquals(Set.of("Source/Renamed.h", "Source/Link.txt"), history.snapshots().getLast().metricsByFile().keySet());
        assertEquals(1, history.snapshots().getLast().linesFor("Source/Renamed.h", true, CountingMetric.RLOC));
    }

    @Test void analyzeAllSamplesEveryNthCommitAcrossTheWholeHistory() throws Exception {
        init();
        for (int i = 1; i <= 7; i++) {
            write("Source/A.cpp", "int a;\n".repeat(i));
            if (i == 4) write("Source/B.cpp", "int b;\n");
            if (i == 6) Files.delete(repository.resolve("Source/B.cpp"));
            commit("c" + i);
        }
        var analyzer = new LocHistoryAnalyzer(repository, List.of());
        var history = analyzer.analyzeAll("HEAD", 3, false, AnalysisProgress.NONE);
        // Newest first, every third commit: c7, c4 and c1; snapshots are returned oldest first.
        assertEquals(List.of("c1", "c4", "c7"), history.snapshots().stream().map(s -> s.commit().subject()).toList());
        assertEquals(List.of(1, 5, 7), history.snapshots().stream().map(s -> s.linesFor("", false)).toList());
        for (LocSnapshot sampled : history.snapshots()) {
            LocSnapshot fresh = new LocHistoryAnalyzer(repository, List.of())
                    .snapshot(sampled.commit().hash(), false, AnalysisProgress.NONE);
            assertEquals(fresh.metricsByFile(), sampled.metricsByFile(), sampled.commit().subject());
        }
        assertThrows(IllegalArgumentException.class, () -> analyzer.analyzeAll("HEAD", 0, false, AnalysisProgress.NONE));
    }

    @Test void analyzesDetachedHead() throws Exception {
        init();
        write("a.cpp", "int a;\n");
        commit("one");
        write("a.cpp", "int a;\nint b;\n");
        commit("two");
        git("checkout", "-q", "--detach", "HEAD~1");
        var analyzer = new LocHistoryAnalyzer(repository, List.of());
        assertEquals("", analyzer.currentBranch(AnalysisProgress.NONE));
        var history = analyzer.analyze("HEAD", 5, 1, false, AnalysisProgress.NONE);
        assertEquals(1, history.snapshots().size());
        assertEquals(1, history.snapshots().getLast().linesFor("", false));
    }

    @Test void cancellationStopsAnalysis() throws Exception {
        init();
        write("a.cpp", "int a;\n");
        commit("one");
        AnalysisProgress cancelled = new AnalysisProgress() {
            @Override public boolean isCancelled() { return true; }
        };
        var error = assertThrows(GitCommandException.class,
                () -> new LocHistoryAnalyzer(repository).analyze("HEAD", 1, 1, false, cancelled));
        assertEquals("Analysis cancelled", error.getMessage());
    }

    @Test void cancellationWhileStreamingFilesStopsPromptly() throws Exception {
        init();
        for (int i = 0; i < 300; i++) write("Source/F" + i + ".cpp", ("int f" + i + ";\n").repeat(50));
        commit("many");
        var updates = new java.util.concurrent.atomic.AtomicInteger();
        AnalysisProgress cancelLater = new AnalysisProgress() {
            @Override public void update(double fraction, String message) { updates.incrementAndGet(); }
            @Override public boolean isCancelled() { return updates.get() >= 2; }
        };
        var error = assertTimeoutPreemptively(java.time.Duration.ofSeconds(30), () -> assertThrows(
                GitCommandException.class, () -> new LocHistoryAnalyzer(repository).analyze("HEAD", 1, 1, false, cancelLater)));
        assertEquals("Analysis cancelled", error.getMessage());
    }

    private void init() throws Exception {
        git("init", "-q");
        git("config", "user.email", "test@example.com");
        git("config", "user.name", "Test");
        git("config", "core.autocrlf", "false");
    }

    private void commit(String message) throws Exception {
        git("add", "-A");
        git("commit", "-q", "-m", message);
    }

    private void write(String path, String content) throws Exception {
        Path file = repository.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private void git(String... args) throws Exception {
        var command = new java.util.ArrayList<>(List.of("git", "-C", repository.toString()));
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), output);
    }
}
