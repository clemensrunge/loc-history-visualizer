package dev.lochistory.analysis;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class GitCommandRunner {
    private final Path requested;
    private volatile Path workingDirectory;

    public GitCommandRunner(Path repository) {
        this.requested = repository;
    }

    /** Reads standard output while Git runs, so very large outputs never need to fit in memory at once. */
    @FunctionalInterface
    public interface OutputHandler {
        void handle(InputStream output) throws IOException, GitCommandException;
    }

    /** Writes standard input on its own thread, so Git can answer requests while they are still being sent. */
    @FunctionalInterface
    public interface InputWriter {
        void write(OutputStream input) throws IOException;
    }

    public String run(AnalysisProgress progress, String... arguments) throws GitCommandException {
        return runWithInput(progress, null, arguments);
    }

    public String runWithInput(AnalysisProgress progress, String input, String... arguments) throws GitCommandException {
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        stream(progress, input == null ? null : out -> out.write(input.getBytes(StandardCharsets.UTF_8)),
                output -> output.transferTo(stdout), arguments);
        return stdout.toString(StandardCharsets.UTF_8);
    }

    /**
     * Runs Git from the repository's top-level directory. Paths from Git therefore stay root-relative even
     * when the IDE project lives in a subdirectory, such as an Unreal project inside a larger repository or
     * Rider's {@code .idea/.idea.Name.dir} project folder.
     */
    public void stream(AnalysisProgress progress, InputWriter input, OutputHandler handler, String... arguments)
            throws GitCommandException {
        List<String> command = new ArrayList<>(List.of("git", "-c", "core.quotePath=false",
                "-C", workingDirectory(progress).toString()));
        command.addAll(List.of(arguments));
        execute(progress, command, input, handler);
    }

    private Path workingDirectory(AnalysisProgress progress) throws GitCommandException {
        Path resolved = workingDirectory;
        if (resolved != null) return resolved;
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        try {
            execute(progress, List.of("git", "-C", requested.toString(), "rev-parse", "--show-toplevel"),
                    null, output -> output.transferTo(stdout));
            String root = stdout.toString(StandardCharsets.UTF_8).trim();
            resolved = root.isEmpty() ? requested : Path.of(root);
        } catch (GitCommandException e) {
            if (e.getMessage().equals("Analysis cancelled")) throw e;
            // Not inside a work tree: keep the requested path so Git reports the precise problem.
            return requested;
        }
        workingDirectory = resolved;
        return resolved;
    }

    private static void execute(AnalysisProgress progress, List<String> command, InputWriter input,
                                OutputHandler handler) throws GitCommandException {
        Process process;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(false).start();
        } catch (IOException e) {
            throw new GitCommandException("Could not run Git: " + e.getMessage());
        }
        AtomicBoolean cancelled = new AtomicBoolean();
        try (ExecutorService helpers = Executors.newFixedThreadPool(3)) {
            Future<byte[]> stderrRead = helpers.submit(() -> process.getErrorStream().readAllBytes());
            Future<?> stdinWrite = helpers.submit(() -> {
                try (OutputStream stdin = process.getOutputStream()) {
                    if (input != null) input.write(stdin);
                }
                return null;
            });
            helpers.submit(() -> {
                // Cancellation must also interrupt a handler that is blocked waiting for Git output.
                while (process.isAlive()) {
                    if (progress.isCancelled()) {
                        cancelled.set(true);
                        process.destroyForcibly();
                        return;
                    }
                    try {
                        process.waitFor(100, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ignored) {
                        return;
                    }
                }
            });
            try (InputStream stdout = process.getInputStream()) {
                handler.handle(stdout);
                stdout.transferTo(OutputStream.nullOutputStream()); // Never leave Git blocked on a full pipe.
            } catch (IOException e) {
                // Stop Git first: the helper threads, which close() waits for, end only when Git exits.
                process.destroyForcibly();
                if (cancelled.get() || progress.isCancelled()) throw new GitCommandException("Analysis cancelled");
                throw new GitCommandException("Could not read Git output: " + e.getMessage());
            } catch (GitCommandException | RuntimeException | Error e) {
                process.destroyForcibly();
                if (cancelled.get() || progress.isCancelled()) throw new GitCommandException("Analysis cancelled");
                throw e;
            }
            process.waitFor();
            if (cancelled.get() || progress.isCancelled()) throw new GitCommandException("Analysis cancelled");
            String stderr = new String(stderrRead.get(), StandardCharsets.UTF_8).trim();
            try {
                stdinWrite.get();
            } catch (ExecutionException e) {
                if (process.exitValue() == 0) throw e;
            }
            if (process.exitValue() != 0 && process.exitValue() != 1) {
                throw new GitCommandException(stderr.isEmpty() ? "Git exited with " + process.exitValue() : stderr);
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new GitCommandException("Git command interrupted");
        } catch (ExecutionException e) {
            throw new GitCommandException("Could not exchange data with Git: " + e.getCause().getMessage());
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
