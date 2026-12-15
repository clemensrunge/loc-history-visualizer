package dev.lochistory.analysis;

import dev.lochistory.model.CommitInfo;
import dev.lochistory.model.CountingMetric;
import dev.lochistory.model.FileMetrics;
import dev.lochistory.model.HistoryResult;
import dev.lochistory.model.LocSnapshot;

import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

public final class LocHistoryAnalyzer {
    /** Dot-directories, common build output, and Unreal Engine's generated per-project and per-plugin folders. */
    private static final Pattern EXCLUDED_PATH = Pattern.compile(
            "(^|/)(?:\\.[^/]+|build|out|target|node_modules|vendor|dist|cmake-build-[^/]*"
                    + "|Binaries|Intermediate|Saved|DerivedDataCache)(?:/|$)");
    /**
     * Formats that are always binary. They are skipped without reading, which matters for Unreal projects
     * that keep tens of gigabytes of assets in Git; any other binary file is still detected from its content.
     */
    private static final Set<String> BINARY_EXTENSIONS = Set.of(
            "uasset", "umap", "ubulk", "uexp", "uptnl", "upk", "utoc", "ucas", "pak", "bk2", "bnk", "wem",
            "bank", "pdb", "dll", "exe", "lib", "pch", "ipch", "so", "dylib", "png", "jpg", "jpeg", "tga",
            "bmp", "psd", "exr", "dds", "tif", "tiff", "gif", "ico", "wav", "mp3", "ogg", "flac", "mp4",
            "mov", "avi", "webm", "zip", "7z", "rar", "gz", "pdf", "xlsx", "xlsm", "docx", "pptx", "ttf",
            "otf", "blend", "hdr");
    /** Git treats a file as binary when its first 8,000 bytes contain a NUL byte. */
    private static final int BINARY_PROBE_BYTES = 8000;
    /** Larger files are data rather than source, and tokenizing them could exhaust an IDE's heap. */
    static final int MAX_TEXT_BYTES = 16 << 20;
    private static final byte[] LFS_POINTER =
            "version https://git-lfs.github.com/spec/v1".getBytes(StandardCharsets.US_ASCII);
    private static final FileMetrics NOT_COUNTED = new FileMetrics(Map.of());
    /** Upper bound for source bytes being measured concurrently, which caps transient tokenizer memory. */
    private static final int IN_FLIGHT_KIB = 16 * 1024;
    /** Approximate heap cost of one file entry in one snapshot. */
    private static final long BYTES_PER_SNAPSHOT_ENTRY = 80;

    private final List<TokenCounter> tokenCounters;
    private final GitCommandRunner git;
    private final Path repository;
    /** Metrics per blob, extension, and binary override: reused across commits, analyses, and refreshes. */
    private final Map<String, FileMetrics> blobMetrics = new ConcurrentHashMap<>();
    private final Map<String, DiskEntry> diskMetrics = new ConcurrentHashMap<>();
    private volatile HeadTree headTree;
    private volatile Path topLevel;

    public LocHistoryAnalyzer(Path repository) {
        this(repository, List.of(new OpenAiTokenCounter(), new ClaudeTokenCounter()));
    }

    public LocHistoryAnalyzer(Path repository, List<TokenCounter> tokenCounters) {
        this.tokenCounters = List.copyOf(tokenCounters);
        this.repository = repository;
        git = new GitCommandRunner(repository);
    }

    public boolean hasGitIgnore() {
        try {
            // Tracked ignore files are found in the index at once; looking for untracked ones walks the whole
            // working tree, which takes seconds in Unreal projects, so that is the last resort.
            return !gitIgnoreFiles(false).isEmpty()
                    || Files.isRegularFile(Path.of(git.run(AnalysisProgress.NONE, "rev-parse", "--show-toplevel").trim(), ".gitignore"))
                    || !gitIgnoreFiles(true).isEmpty();
        } catch (GitCommandException ignored) {
            return Files.isRegularFile(repository.resolve(".gitignore"));
        }
    }

    private List<String> gitIgnoreFiles(boolean untracked) throws GitCommandException {
        List<String> arguments = new ArrayList<>(List.of("ls-files", "--full-name"));
        arguments.addAll(untracked ? List.of("--others", "--exclude-standard") : List.of("--cached"));
        arguments.addAll(List.of("--", ".gitignore", "**/.gitignore"));
        return git.run(AnalysisProgress.NONE, arguments.toArray(String[]::new)).lines()
                .map(String::trim).filter(value -> !value.isEmpty()).toList();
    }

    public List<GitIgnoreRule> gitIgnoreRules() {
        try {
            String rootText = git.run(AnalysisProgress.NONE, "rev-parse", "--show-toplevel").trim();
            if (rootText.isEmpty()) return List.of();
            Path root = Path.of(rootText).toAbsolutePath().normalize();
            // Tracked ignore files plus an untracked root one; searching for other untracked ones walks the
            // whole working tree. Check-ignore still applies every ignore file when counting.
            Set<String> listed = new LinkedHashSet<>(gitIgnoreFiles(false));
            if (Files.isRegularFile(root.resolve(".gitignore"))) listed.add(".gitignore");
            List<GitIgnoreRule> rules = new ArrayList<>();
            for (String relative : listed) {
                Path file = root.resolve(relative).normalize();
                if (!file.startsWith(root) || !Files.isRegularFile(file)) continue;
                for (String line : Files.readAllLines(file)) {
                    String pattern = line.trim();
                    if (!pattern.isEmpty() && !pattern.startsWith("#") && !pattern.startsWith("!")) {
                        rules.add(new GitIgnoreRule(relative, pattern));
                    }
                }
            }
            return List.copyOf(rules);
        } catch (GitCommandException | IOException ignored) {
            return List.of();
        }
    }

    public List<String> branches(AnalysisProgress progress) throws GitCommandException {
        String output = git.run(progress, "for-each-ref", "--format=%(refname:short)",
                "refs/heads", "refs/remotes");
        return output.lines()
                .map(String::trim)
                .filter(name -> !name.isEmpty() && !name.endsWith("/HEAD"))
                .distinct()
                .sorted()
                .toList();
    }

    /** The checked-out branch, or an empty string for a detached HEAD. */
    public String currentBranch(AnalysisProgress progress) throws GitCommandException {
        return git.run(progress, "branch", "--show-current").trim();
    }

    public HistoryResult analyze(String branch, int maximumCommits, int sampleEvery,
                                 AnalysisProgress progress) throws GitCommandException {
        return analyze(branch, maximumCommits, sampleEvery, hasGitIgnore(), progress);
    }

    public HistoryResult analyze(String branch, int maximumCommits, int sampleEvery,
                                 boolean respectGitIgnore, AnalysisProgress progress) throws GitCommandException {
        return analyze(branch, maximumCommits, sampleEvery, respectGitIgnore, PathExclusions.NONE, progress);
    }

    public HistoryResult analyze(String branch, int maximumCommits, int sampleEvery, boolean respectGitIgnore,
                                 PathExclusions exclusions, AnalysisProgress progress) throws GitCommandException {
        requirePositive(sampleEvery);
        List<CommitInfo> all = readCommits(branch, maximumCommits * sampleEvery, progress);
        return analyzeCommits(branch, sample(all, sampleEvery, maximumCommits), respectGitIgnore, exclusions, progress);
    }

    public HistoryResult analyzeAll(String branch, boolean respectGitIgnore,
                                    AnalysisProgress progress) throws GitCommandException {
        return analyzeAll(branch, 1, respectGitIgnore, PathExclusions.NONE, progress);
    }

    /** Every {@code sampleEvery}th first-parent commit, from the newest back to the initial commit. */
    public HistoryResult analyzeAll(String branch, int sampleEvery, boolean respectGitIgnore,
                                    PathExclusions exclusions, AnalysisProgress progress) throws GitCommandException {
        requirePositive(sampleEvery);
        List<CommitInfo> all = readCommits(branch, 0, progress);
        return analyzeCommits(branch, sample(all, sampleEvery, Integer.MAX_VALUE), respectGitIgnore, exclusions, progress);
    }

    private static void requirePositive(int sampleEvery) {
        if (sampleEvery < 1) throw new IllegalArgumentException("Sample every must be at least 1");
    }

    private static List<CommitInfo> sample(List<CommitInfo> newestFirst, int sampleEvery, int maximumCommits) {
        List<CommitInfo> sampled = new ArrayList<>();
        for (int i = 0; i < newestFirst.size() && sampled.size() < maximumCommits; i += sampleEvery) {
            sampled.add(newestFirst.get(i));
        }
        return sampled;
    }

    private HistoryResult analyzeCommits(String branch, List<CommitInfo> sampledNewestFirst,
                                         boolean respectGitIgnore, PathExclusions exclusions,
                                         AnalysisProgress progress) throws GitCommandException {
        Filters filters = new Filters(respectGitIgnore && hasGitIgnore(), exclusions);
        List<LocSnapshot> snapshots = new ArrayList<>();
        int total = sampledNewestFirst.size();
        long entryBudget = Runtime.getRuntime().maxMemory() / 2 / BYTES_PER_SNAPSHOT_ENTRY;
        long storedEntries = 0;
        SortedMap<String, String> files = null;
        String previous = null;
        for (int i = total - 1; i >= 0; i--) {
            if (progress.isCancelled()) throw new GitCommandException("Analysis cancelled");
            CommitInfo commit = sampledNewestFirst.get(i);
            int done = total - 1 - i;
            AnalysisProgress step = scaled(progress, done / (double) Math.max(1, total), 1.0 / Math.max(1, total),
                    "Counting " + commit.shortHash() + " (" + (done + 1) + " of " + total + ")");
            step.update(0, "");
            if (previous == null) files = readTree(commit.hash(), step);
            else applyDiff(files, previous, commit.hash(), step);
            previous = commit.hash();
            Map<String, FileMetrics> measured = measure(files, filters, step);
            snapshots.add(new LocSnapshot(commit, measured));
            storedEntries += measured.size();
            long projected = storedEntries + (long) measured.size() * i;
            if (projected > entryBudget) {
                long fit = Math.max(1, entryBudget / Math.max(1, measured.size()));
                throw new GitCommandException(String.format(Locale.ROOT,
                        "%,d snapshots of about %,d files would not fit in the available memory. "
                                + "Analyze at most about %,d commits at a time, for example with a larger "
                                + "\"Sample every\" value.", total, measured.size(), fit));
            }
        }
        return new HistoryResult(branch, snapshots);
    }

    public LocSnapshot snapshot(String ref, AnalysisProgress progress) throws GitCommandException {
        return snapshot(ref, hasGitIgnore(), progress);
    }

    public LocSnapshot snapshot(String ref, boolean respectGitIgnore, AnalysisProgress progress) throws GitCommandException {
        List<CommitInfo> commits = readCommits(ref, 1, progress);
        if (commits.isEmpty()) throw new GitCommandException("No commit found for " + ref);
        CommitInfo commit = commits.get(0);
        Filters filters = new Filters(respectGitIgnore && hasGitIgnore(), PathExclusions.NONE);
        return new LocSnapshot(commit, measure(readTree(commit.hash(), progress), filters, progress));
    }

    /**
     * The names a file had on the first-parent history of {@code tip}, newest first, so a graph can follow it
     * across renames such as an Unreal module rename. A path that was renamed away is first followed forward
     * to its latest name. A path Git never knew is returned alone.
     */
    public List<String> fileNames(String path, String tip, AnalysisProgress progress) throws GitCommandException {
        String name = path;
        String revision = tip;
        for (int step = 0; !exists(revision, name, progress); step++) {
            String removal = git.run(progress, "log", "--first-parent", "-1", "--format=%H",
                    "--end-of-options", revision, "--", name).trim();
            if (removal.isEmpty() || step == 32) return List.of(path);
            String renamed = renamedTo(removal, name, progress);
            if (renamed == null) {
                revision = removal + "^"; // Deleted: its history ends in the commit before.
                break;
            }
            name = renamed;
        }
        List<String> names = new ArrayList<>(List.of(name));
        String log = git.run(progress, "log", "--first-parent", "--follow", "--name-status", "--format=",
                "--end-of-options", revision, "--", name);
        for (String line : log.lines().toList()) {
            String[] fields = line.split("\t");
            if (fields.length == 3 && fields[0].startsWith("R") && !names.contains(fields[1])) names.add(fields[1]);
        }
        return List.copyOf(names);
    }

    private boolean exists(String revision, String path, AnalysisProgress progress) throws GitCommandException {
        return !git.run(progress, "rev-parse", "--verify", "-q", revision + ":" + path).isBlank();
    }

    /** The new name of {@code path} if the first-parent commit renamed it. */
    private String renamedTo(String commit, String path, AnalysisProgress progress) throws GitCommandException {
        String[] fields = git.run(progress, "diff-tree", "-r", "-M", "-z", "--name-status",
                "--end-of-options", commit + "^", commit).split("\0");
        for (int i = 0; i < fields.length; i++) {
            if (fields[i].startsWith("R") || fields[i].startsWith("C")) {
                if (i + 2 < fields.length && fields[i].startsWith("R") && fields[i + 1].equals(path)) return fields[i + 2];
                i += 2;
            } else {
                i++;
            }
        }
        return null;
    }

    /**
     * Fingerprints the working tree: HEAD, Git's status, and the size and time of every file that status
     * lists. Files that status does not list match the index, so large repositories need no full scan.
     */
    public String workingTreeRevision(AnalysisProgress progress) throws GitCommandException, IOException {
        Path root = topLevel(progress);
        StringBuilder revision = new StringBuilder(git.run(progress, "rev-parse", "HEAD"));
        String status = status(progress);
        revision.append(status);
        for (String path : statusPaths(status)) {
            Path file = root.resolve(path);
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                revision.append('\0').append(path).append(':').append(Files.size(file))
                        .append(':').append(Files.getLastModifiedTime(file));
            }
        }
        return revision.toString();
    }

    public HistoryResult appendWorkingTree(HistoryResult history, AnalysisProgress progress)
            throws GitCommandException, IOException {
        return appendWorkingTree(history, PathExclusions.NONE, progress);
    }

    public HistoryResult appendWorkingTree(HistoryResult history, PathExclusions exclusions, AnalysisProgress progress)
            throws GitCommandException, IOException {
        String status = status(progress);
        if (status.isEmpty()) return history;
        List<LocSnapshot> snapshots = new ArrayList<>(history.snapshots());
        snapshots.add(workingTreeSnapshot(status, exclusions, progress));
        return new HistoryResult(history.branch(), snapshots);
    }

    /** Counts current disk contents, including non-ignored untracked files, without changing Git state. */
    public LocSnapshot workingTreeSnapshot(AnalysisProgress progress) throws GitCommandException, IOException {
        return workingTreeSnapshot(status(progress), PathExclusions.NONE, progress);
    }

    private LocSnapshot workingTreeSnapshot(String status, PathExclusions exclusions, AnalysisProgress progress)
            throws GitCommandException, IOException {
        Path root = topLevel(progress);
        String head = git.run(progress, "rev-parse", "HEAD").trim();
        HeadTree cached = headTree;
        if (cached == null || !cached.commit().equals(head)) {
            cached = new HeadTree(head, readTree(head, scaled(progress, 0, 0.3, "Reading HEAD")));
            headTree = cached;
        }
        // Unlisted files equal HEAD and reuse its blob metrics; listed files are read from disk.
        SortedMap<String, String> committed = new TreeMap<>(cached.files());
        Set<String> changed = statusPaths(status);
        Map<String, Path> local = new TreeMap<>();
        for (String path : changed) {
            committed.remove(path);
            Path file = root.resolve(path);
            if (isCandidate(path) && !exclusions.excludes(path) && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                local.put(path, file);
            }
        }
        // The working-tree point always honors current ignore rules, including for tracked files.
        Filters filters = new Filters(true, exclusions);
        Map<String, FileMetrics> metrics = new TreeMap<>(measure(committed, filters,
                scaled(progress, 0.3, 0.6, "Counting unchanged files")));
        filters.prepare(local.keySet(), progress);
        for (var entry : local.entrySet()) {
            if (progress.isCancelled()) throw new GitCommandException("Analysis cancelled");
            String path = entry.getKey();
            if (filters.ignored.contains(path)) continue;
            FileMetrics value = measureDisk(path, entry.getValue(), filters.textOverride(path));
            if (value != NOT_COUNTED) metrics.put(path, value);
        }
        return new LocSnapshot(new CommitInfo("WORKTREE", Instant.now(), "Local working tree"), metrics);
    }

    /** The repository's top-level folder, which every analyzed path is relative to. */
    public Path topLevel(AnalysisProgress progress) throws GitCommandException {
        Path known = topLevel;
        if (known == null) topLevel = known = Path.of(git.run(progress, "rev-parse", "--show-toplevel").trim());
        return known;
    }

    private String status(AnalysisProgress progress) throws GitCommandException {
        // Background polling must not take Git's index lock away from the user's own Git commands.
        return git.run(progress, "--no-optional-locks", "status", "--porcelain=v1", "-z", "--untracked-files=all");
    }

    private static Set<String> statusPaths(String status) {
        Set<String> paths = new TreeSet<>();
        String[] records = status.split("\0");
        for (int i = 0; i < records.length; i++) {
            String record = records[i];
            if (record.length() < 4) continue;
            paths.add(record.substring(3));
            char index = record.charAt(0);
            // Renames and copies are followed by their source path.
            if ((index == 'R' || index == 'C') && i + 1 < records.length) paths.add(records[++i]);
        }
        return paths;
    }

    private FileMetrics measureDisk(String path, Path file, Boolean textOverride) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        DiskEntry cached = diskMetrics.get(path);
        if (cached != null && cached.size() == attributes.size()
                && cached.modified() == attributes.lastModifiedTime().toMillis()
                && java.util.Objects.equals(cached.textOverride(), textOverride)) return cached.metrics();
        FileMetrics metrics;
        if (attributes.size() == 0 || attributes.size() > MAX_TEXT_BYTES) {
            metrics = NOT_COUNTED;
        } else {
            try (InputStream input = Files.newInputStream(file)) {
                byte[] probe = input.readNBytes(BINARY_PROBE_BYTES);
                // Binary files are recognized from their first bytes and never read completely.
                if (textOverride == null && isNotSource(probe)) metrics = NOT_COUNTED;
                else metrics = measureText(path, concat(probe, input.readAllBytes()), textOverride);
            }
        }
        diskMetrics.put(path, new DiskEntry(attributes.size(), attributes.lastModifiedTime().toMillis(),
                textOverride, metrics));
        return metrics;
    }

    private List<CommitInfo> readCommits(String branch, int limit, AnalysisProgress progress)
            throws GitCommandException {
        List<String> arguments = new ArrayList<>(List.of(
                "log", "--first-parent", "--format=%H%x09%ct%x09%s"));
        if (limit > 0) {
            arguments.add("-n");
            arguments.add(Integer.toString(limit));
        }
        arguments.add("--end-of-options");
        arguments.add(branch);
        String output = git.run(progress, arguments.toArray(String[]::new));
        List<CommitInfo> commits = new ArrayList<>();
        for (String line : output.lines().toList()) {
            String[] fields = line.split("\\t", 3);
            if (fields.length == 3) {
                commits.add(new CommitInfo(fields[0], Instant.ofEpochSecond(Long.parseLong(fields[1])), fields[2]));
            }
        }
        return commits;
    }

    /** Regular files that might be source, keyed by root-relative path with their blob IDs. */
    private SortedMap<String, String> readTree(String commit, AnalysisProgress progress) throws GitCommandException {
        SortedMap<String, String> files = new TreeMap<>();
        git.stream(progress, null, output -> forEachRecord(output, record -> {
            int tab = record.indexOf('\t');
            if (tab < 0) return;
            String[] metadata = record.substring(0, tab).split(" ");
            String path = record.substring(tab + 1);
            if (metadata.length == 3 && metadata[1].equals("blob") && metadata[0].startsWith("100")
                    && isCandidate(path)) {
                files.put(path, metadata[2]);
            }
        }), "ls-tree", "-r", "-z", "--full-tree", "--end-of-options", commit);
        return files;
    }

    /** Moves a file list from one commit to another, reading only the paths that differ. */
    private void applyDiff(SortedMap<String, String> files, String from, String to, AnalysisProgress progress)
            throws GitCommandException {
        String[] pending = {null};
        git.stream(progress, null, output -> forEachRecord(output, record -> {
            if (pending[0] == null) {
                pending[0] = record;
                return;
            }
            // ":<old mode> <new mode> <old blob> <new blob> <status>" followed by the path.
            String[] metadata = pending[0].split(" ");
            pending[0] = null;
            if (metadata.length < 5) return;
            boolean regular = metadata[1].startsWith("100") && !metadata[4].startsWith("D");
            if (regular && isCandidate(record)) files.put(record, metadata[3]);
            else files.remove(record);
        }), "diff-tree", "-r", "-z", "--no-renames", "--no-commit-id", "--end-of-options", from, to);
    }

    private static boolean isCandidate(String path) {
        return !EXCLUDED_PATH.matcher(path).find() && !BINARY_EXTENSIONS.contains(extension(path));
    }

    private Map<String, FileMetrics> measure(SortedMap<String, String> files, Filters filters,
                                             AnalysisProgress progress) throws GitCommandException {
        // Excluded folders and file types are dropped first, so Git never checks, reads, or sends them.
        Set<String> included = new LinkedHashSet<>();
        for (String path : files.keySet()) if (!filters.exclusions.excludes(path)) included.add(path);
        filters.prepare(included, progress);
        Map<String, String> keys = new LinkedHashMap<>();
        Map<String, Map<String, Request>> missing = new LinkedHashMap<>();
        for (var entry : files.entrySet()) {
            String path = entry.getKey();
            if (!included.contains(path) || filters.ignored.contains(path)) continue;
            Boolean textOverride = filters.textOverride(path);
            if (Boolean.FALSE.equals(textOverride)) continue;
            String key = entry.getValue() + ':' + extension(path) + (textOverride == null ? "" : "!");
            keys.put(path, key);
            if (!blobMetrics.containsKey(key)) {
                missing.computeIfAbsent(entry.getValue(), ignored -> new LinkedHashMap<>())
                        .putIfAbsent(key, new Request(path, textOverride));
            }
        }
        if (!missing.isEmpty()) readBlobs(missing, progress);
        Map<String, FileMetrics> result = new LinkedHashMap<>();
        keys.forEach((path, key) -> {
            FileMetrics value = blobMetrics.get(key);
            if (value != null && value != NOT_COUNTED) result.put(path, value);
        });
        return result;
    }

    /** Streams all missing blobs through one Git process and measures them on several threads. */
    private void readBlobs(Map<String, Map<String, Request>> missing, AnalysisProgress progress)
            throws GitCommandException {
        List<String> blobs = new ArrayList<>(missing.keySet());
        int threads = Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors() - 1));
        Semaphore inFlight = new Semaphore(IN_FLIGHT_KIB);
        List<Future<?>> work = new ArrayList<>();
        ExecutorService workers = Executors.newFixedThreadPool(threads, runnable -> {
            Thread thread = new Thread(runnable, "LOC history counter");
            thread.setDaemon(true);
            return thread;
        });
        try {
            git.stream(progress, input -> {
                for (String blob : blobs) input.write((blob + "\n").getBytes(StandardCharsets.US_ASCII));
            }, output -> {
                BlobReader reader = new BlobReader(output);
                for (int i = 0; i < blobs.size(); i++) {
                    if (progress.isCancelled()) throw new GitCommandException("Analysis cancelled");
                    if (i % 200 == 0) {
                        progress.update(i / (double) blobs.size(),
                                String.format(Locale.ROOT, "Reading %,d of %,d new files", i, blobs.size()));
                    }
                    String blob = blobs.get(i);
                    Map<String, Request> requests = missing.get(blob);
                    long size = reader.header(blob);
                    byte[] probe = reader.read((int) Math.min(size, BINARY_PROBE_BYTES));
                    boolean forced = requests.values().stream().anyMatch(request -> request.textOverride() != null);
                    if (size == 0 || size > MAX_TEXT_BYTES || (!forced && isNotSource(probe))) {
                        // Skip unread content as it streams past, so large binaries never occupy the heap.
                        reader.skip(size - probe.length);
                        requests.keySet().forEach(key -> blobMetrics.put(key, NOT_COUNTED));
                        continue;
                    }
                    byte[] content = concat(probe, reader.read((int) (size - probe.length)));
                    reader.finish();
                    int permits = (int) Math.max(1, Math.min(IN_FLIGHT_KIB, size / 1024));
                    acquire(inFlight, permits, progress);
                    work.add(workers.submit(() -> {
                        try {
                            requests.forEach((key, request) ->
                                    blobMetrics.put(key, measureText(request.path(), content, request.textOverride())));
                        } finally {
                            inFlight.release(permits);
                        }
                    }));
                }
            }, "cat-file", "--batch");
            for (Future<?> future : work) future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GitCommandException("Analysis interrupted");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException runtime) throw runtime;
            if (e.getCause() instanceof Error error) throw error;
            throw new GitCommandException("Could not count files: " + e.getCause().getMessage());
        } finally {
            workers.shutdownNow();
        }
    }

    private static void acquire(Semaphore semaphore, int permits, AnalysisProgress progress)
            throws GitCommandException {
        try {
            while (!semaphore.tryAcquire(permits, 100, TimeUnit.MILLISECONDS)) {
                if (progress.isCancelled()) throw new GitCommandException("Analysis cancelled");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GitCommandException("Analysis interrupted");
        }
    }

    private FileMetrics measureText(String path, byte[] bytes, Boolean textOverride) {
        if (bytes.length == 0) return NOT_COUNTED;
        if (textOverride == null && isNotSource(bytes)) return NOT_COUNTED;
        String text = new String(bytes, StandardCharsets.UTF_8);
        LineClassifier.State state = new LineClassifier.State();
        int loc = 0;
        int rloc = 0;
        // Split only at LF, matching git grep's physical-line counting.
        int start = 0;
        while (start < text.length()) {
            int end = text.indexOf('\n', start);
            if (end < 0) end = text.length();
            loc++;
            if (LineClassifier.hasCode(path, text.substring(start, end), state)) rloc++;
            start = end + 1;
        }
        Map<CountingMetric, Integer> counts = new EnumMap<>(CountingMetric.class);
        counts.put(CountingMetric.LOC, loc);
        counts.put(CountingMetric.RLOC, rloc);
        for (TokenCounter counter : tokenCounters) counts.put(counter.metric(), counter.count(text));
        return new FileMetrics(counts);
    }

    /** Binary content by Git's NUL-byte heuristic, or a Git LFS pointer standing in for a stored file. */
    private static boolean isNotSource(byte[] bytes) {
        int limit = Math.min(bytes.length, BINARY_PROBE_BYTES);
        for (int i = 0; i < limit; i++) if (bytes[i] == 0) return true;
        return bytes.length >= LFS_POINTER.length
                && Arrays.equals(bytes, 0, LFS_POINTER.length, LFS_POINTER, 0, LFS_POINTER.length);
    }

    private static byte[] concat(byte[] first, byte[] second) {
        if (second.length == 0) return first;
        byte[] joined = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, joined, first.length, second.length);
        return joined;
    }

    private static String extension(String path) {
        int slash = path.lastIndexOf('/');
        int dot = path.lastIndexOf('.');
        return dot <= slash ? "" : path.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    @FunctionalInterface
    private interface RecordConsumer {
        void accept(String record) throws GitCommandException;
    }

    /** Splits NUL-terminated UTF-8 records as they arrive. */
    private static void forEachRecord(InputStream input, RecordConsumer consumer)
            throws IOException, GitCommandException {
        byte[] buffer = new byte[1 << 16];
        ByteArrayOutputStream record = new ByteArrayOutputStream(256);
        int read;
        while ((read = input.read(buffer)) >= 0) {
            int start = 0;
            for (int i = 0; i < read; i++) {
                if (buffer[i] != 0) continue;
                record.write(buffer, start, i - start);
                consumer.accept(record.toString(StandardCharsets.UTF_8));
                record.reset();
                start = i + 1;
            }
            record.write(buffer, start, read - start);
        }
        if (record.size() > 0) consumer.accept(record.toString(StandardCharsets.UTF_8));
    }

    private static AnalysisProgress scaled(AnalysisProgress progress, double offset, double span, String label) {
        return new AnalysisProgress() {
            @Override public void update(double fraction, String message) {
                progress.update(offset + span * Math.max(0, Math.min(1, fraction)),
                        message.isEmpty() ? label : label + ": " + message);
            }
            @Override public boolean isCancelled() { return progress.isCancelled(); }
        };
    }

    /** Parses {@code git cat-file --batch} responses. */
    private static final class BlobReader {
        private final InputStream input;

        BlobReader(InputStream input) {
            this.input = new java.io.BufferedInputStream(input, 1 << 16);
        }

        long header(String blob) throws IOException, GitCommandException {
            ByteArrayOutputStream line = new ByteArrayOutputStream(64);
            int value;
            while ((value = input.read()) >= 0 && value != '\n') line.write(value);
            if (value < 0) throw new GitCommandException("Git stopped before sending " + blob);
            String[] fields = line.toString(StandardCharsets.US_ASCII).split(" ");
            if (fields.length != 3 || !fields[1].equals("blob")) {
                throw new GitCommandException("Could not read Git object " + blob + ": " + line);
            }
            return Long.parseLong(fields[2]);
        }

        byte[] read(int length) throws IOException, GitCommandException {
            byte[] bytes = input.readNBytes(length);
            if (bytes.length != length) throw new GitCommandException("Git output ended unexpectedly");
            return bytes;
        }

        void skip(long length) throws IOException {
            input.skipNBytes(length);
            finish();
        }

        void finish() throws IOException {
            input.read(); // Each object is followed by a line feed.
        }
    }

    /** Ignore rules and binary attributes for paths, evaluated once per analysis in batches. */
    private final class Filters {
        private final boolean respectGitIgnore;
        private final PathExclusions exclusions;
        private final Set<String> known = new HashSet<>();
        private final Set<String> ignored = new HashSet<>();
        /** TRUE forces text and FALSE forces binary, as Git's {@code diff} attribute does for grep. */
        private final Map<String, Boolean> overrides = new HashMap<>();

        Filters(boolean respectGitIgnore, PathExclusions exclusions) {
            this.respectGitIgnore = respectGitIgnore;
            this.exclusions = exclusions;
        }

        Boolean textOverride(String path) {
            return overrides.get(path);
        }

        void prepare(Set<String> paths, AnalysisProgress progress) throws GitCommandException {
            List<String> unknown = paths.stream().filter(path -> !known.contains(path)).toList();
            if (unknown.isEmpty()) return;
            String input = String.join("\0", unknown) + "\0";
            // Both checks read every path; running them side by side hides the shorter one.
            CompletableFuture<String> ignoreCheck = !respectGitIgnore ? CompletableFuture.completedFuture("")
                    : CompletableFuture.supplyAsync(() -> {
                        try {
                            return git.runWithInput(progress, input, "check-ignore", "--no-index", "-z", "--stdin");
                        } catch (GitCommandException e) {
                            throw new CompletionException(e);
                        }
                    });
            String[] attributes = git.runWithInput(progress, input, "check-attr", "-z", "--stdin", "diff").split("\0");
            try {
                for (String path : ignoreCheck.join().split("\0")) {
                    if (!path.isEmpty()) ignored.add(path);
                }
            } catch (CompletionException e) {
                if (e.getCause() instanceof GitCommandException failure) throw failure;
                throw e;
            }
            for (int i = 0; i + 2 < attributes.length; i += 3) {
                if (attributes[i + 2].equals("unset")) overrides.put(attributes[i], Boolean.FALSE);
                else if (attributes[i + 2].equals("set")) overrides.put(attributes[i], Boolean.TRUE);
            }
            known.addAll(unknown);
        }
    }

    private record Request(String path, Boolean textOverride) {}

    private record HeadTree(String commit, SortedMap<String, String> files) {}

    private record DiskEntry(long size, long modified, Boolean textOverride, FileMetrics metrics) {}
}
