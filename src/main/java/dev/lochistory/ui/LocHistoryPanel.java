package dev.lochistory.ui;

import dev.lochistory.model.CountingMetric;

import com.intellij.icons.AllIcons;
import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.util.IconUtil;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.JBColor;
import dev.lochistory.analysis.GitCommandException;
import dev.lochistory.analysis.AnalysisProgress;
import dev.lochistory.analysis.LocHistoryAnalyzer;
import dev.lochistory.analysis.GitIgnoreRule;
import dev.lochistory.analysis.PathExclusions;
import dev.lochistory.model.HistoryResult;
import dev.lochistory.model.LocSnapshot;
import org.jetbrains.annotations.NotNull;

import javax.swing.*;
import javax.swing.event.TreeSelectionEvent;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.TreePath;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

final class LocHistoryPanel extends JPanel {
    private int oldTooltipDelay;
    private int oldReshowDelay;
    private final Project project;
    private final JComboBox<String> branches = new JComboBox<>();
    private final JButton refreshBranches = new JButton(AllIcons.Actions.Refresh);
    private final JSpinner maximumCommits = new JSpinner(new SpinnerNumberModel(60, 1, 999_999, 10));
    private final JSpinner sampleEvery = new JSpinner(new SpinnerNumberModel(1, 1, 100, 1));
    private final JButton analyze = new JButton("Analyze");
    private final RunGreenButton analyzeAll = new RunGreenButton("Analyze All");
    private final JCheckBox respectGitIgnore = new JCheckBox("Respect .gitignore", true);
    private final JComboBox<String> excludedTypes = new JComboBox<>();
    private final JComboBox<CountingMetric> metric = new JComboBox<>(CountingMetric.values());
    private final JComboBox<String> xAxis = new JComboBox<>(new String[] {"X axis: per commit", "X axis: by time"});
    private final JBLabel status = new JBLabel("Finding Git branches…");
    private final JTree tree = new JTree(new DefaultMutableTreeNode("No history loaded"));
    private final LocChartPanel chart = new LocChartPanel();
    private final LocTreemapPanel treemap = new LocTreemapPanel();
    private HistoryResult result;
    private HistoryResult rawResult;
    private HistoryResult visualResult;
    private boolean busy;
    private LocSnapshot diffFrom;
    private LocSnapshot diffTo;
    private final Set<String> excludedExtensions = new TreeSet<>();
    private final Set<String> excludedDirectories = new TreeSet<>();
    private List<GitIgnoreRule> gitIgnoreRules = List.of();
    private boolean updatingExcludedTypes;
    private boolean lastAnalysisAll;
    private HistoryResult committedResult;
    private String workingTreeRevision;
    private boolean refreshingWorkingTree;
    private final Timer workingTreeTimer = new Timer(5000, event -> refreshWorkingTree());
    /** Large repositories take longer to check, so checks back off to a multiple of their duration. */
    private volatile long nextWorkingTreeCheck;
    private LocHistoryAnalyzer analyzer;
    private Path analyzerDirectory;
    /** What the current results skipped while counting; including any of it again needs a new analysis. */
    private PathExclusions analyzedExclusions = PathExclusions.NONE;
    /** Each file's names across renames, newest first, keyed by path; cleared with every analysis. */
    private final java.util.Map<String, List<String>> fileNames = new java.util.HashMap<>();
    private volatile int fileNamesRequest;

    LocHistoryPanel(Project project) {
        super(new BorderLayout());
        this.project = project;
        JSpinner.NumberEditor commitEditor = new JSpinner.NumberEditor(maximumCommits, "0");
        commitEditor.getTextField().setColumns(6);
        maximumCommits.setEditor(commitEditor);
        metric.setSelectedItem(CountingMetric.RLOC);
        add(buildToolbar(), BorderLayout.NORTH);

        tree.setRootVisible(true);
        tree.addTreeSelectionListener(this::selectionChanged);
        tree.addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent event) { maybeShowTreeMenu(event); }
            @Override public void mouseReleased(MouseEvent event) { maybeShowTreeMenu(event); }
            @Override public void mouseClicked(MouseEvent event) {
                // Selecting does not open files: the panel also selects tree entries itself, for example after an exclusion.
                if (!SwingUtilities.isLeftMouseButton(event) || event.getClickCount() != 2) return;
                TreePath clicked = tree.getPathForLocation(event.getX(), event.getY());
                if (clicked != null && clicked.getLastPathComponent() instanceof DefaultMutableTreeNode node
                        && node.getUserObject() instanceof PathNode path && path.file()) {
                    openInEditor(path);
                }
            }
        });
        JSplitPane visualSplit = new JSplitPane(JSplitPane.VERTICAL_SPLIT, treemap, chart);
        visualSplit.setResizeWeight(0.58);
        visualSplit.setBorder(BorderFactory.createEmptyBorder());
        JSplitPane mainSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, new JBScrollPane(tree), visualSplit);
        mainSplit.setResizeWeight(0.28);
        mainSplit.setBorder(BorderFactory.createEmptyBorder());
        add(mainSplit, BorderLayout.CENTER);
        treemap.setSelectionListener(this::showHistory);
        treemap.setExcludeListener(this::excludeFileType);
        treemap.setOpenListener(this::openInEditor);
        chart.setExcludeListener(this::excludeFileType);
        // The treemap shows only what is counted, so excluded folders free their area for the remaining code.
        chart.setRangeListener((from, to) -> {
            diffFrom = from;
            diffTo = to;
            treemap.showDiff(diffFrom, diffTo, selectedMetric());
        }, () -> {
            diffFrom = null;
            diffTo = null;
            if (result != null && !result.snapshots().isEmpty()) {
                treemap.showSnapshot(result.snapshots().get(result.snapshots().size() - 1), selectedMetric());
            }
        });

        analyze.addActionListener(event -> {
            analyzeAll.clearHighlight();
            analyzeSelectedBranch();
        });
        refreshBranches.addActionListener(event -> loadBranches());
        analyzeAll.addActionListener(event -> {
            analyzeAll.clearHighlight();
            analyzeEntireBranch();
        });
        metric.addActionListener(event -> refreshVisuals());
        xAxis.addActionListener(event -> chart.setTimeScale(xAxis.getSelectedIndex() == 1));
        respectGitIgnore.addActionListener(event -> {
            refreshExcludedTypesDropdown();
            if (rawResult != null && !busy) startAnalysis(lastAnalysisAll);
        });
        respectGitIgnore.setVisible(false);
        ExclusionSettings.read(PropertiesComponent.getInstance(project).getValue(ExclusionSettings.KEY),
                excludedDirectories, excludedExtensions);
        refreshExcludedTypesDropdown();
        excludedTypes.addActionListener(event -> removeSelectedExclusion());
        loadBranches();
    }

    @Override
    public void addNotify() {
        super.addNotify();
        workingTreeTimer.start();
        ToolTipManager manager = ToolTipManager.sharedInstance();
        oldTooltipDelay = manager.getInitialDelay();
        oldReshowDelay = manager.getReshowDelay();
        manager.setInitialDelay(100);
        manager.setReshowDelay(20);
    }

    @Override
    public void removeNotify() {
        workingTreeTimer.stop();
        ToolTipManager manager = ToolTipManager.sharedInstance();
        manager.setInitialDelay(oldTooltipDelay);
        manager.setReshowDelay(oldReshowDelay);
        super.removeNotify();
    }

    private JComponent buildToolbar() {
        JPanel controls = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 5));
        branches.setPrototypeDisplayValue("origin/a-long-feature-branch");
        excludedTypes.setPrototypeDisplayValue("Excluded: 999 (manual 99 + .gitignore 900)");
        JBLabel branchLabel = new JBLabel("Branch:");
        explain(branchLabel, "Select the local or remote Git branch to inspect. Analysis never checks out or changes the branch.");
        explain(branches, "The Git branch whose first-parent commit history will be analyzed without changing your working tree.");
        controls.add(branchLabel);
        controls.add(branches);
        refreshBranches.setMargin(new Insets(2, 2, 2, 2));
        Dimension refreshSize = refreshBranches.getPreferredSize();
        int refreshWidth = Math.max(1, Math.round(refreshSize.width * 0.3f));
        float iconScale = Math.min(1f, refreshWidth / (float) AllIcons.Actions.Refresh.getIconWidth());
        refreshBranches.setIcon(IconUtil.scale(AllIcons.Actions.Refresh, refreshBranches, iconScale));
        refreshBranches.setBorder(BorderFactory.createEmptyBorder());
        refreshBranches.setMargin(new Insets(0, 0, 0, 0));
        refreshBranches.setPreferredSize(new Dimension(refreshWidth, refreshSize.height));
        refreshBranches.getAccessibleContext().setAccessibleName("Refresh branches");
        explain(refreshBranches, "Refresh the available local and remote Git branches.");
        controls.add(refreshBranches);
        JBLabel commitsLabel = new JBLabel("Commits:");
        explain(commitsLabel, "Maximum number of historical snapshots to include in the graph.");
        explain(maximumCommits, "Maximum sampled commits to analyze. Larger values provide more history but take longer.");
        controls.add(commitsLabel);
        controls.add(maximumCommits);
        JBLabel sampleLabel = new JBLabel("Sample every:");
        explain(sampleLabel, "Controls the distance between analyzed commits on the branch's first-parent history.");
        explain(sampleEvery, "Analyze every Nth commit, with both Analyze and Analyze All. Increase this to cover a longer period with less processing.");
        explain(analyze, "Read the selected branch's commits and calculate LOC, RLOC, OpenAI tokens and Claude tokens for every included file and folder.");
        explain(analyzeAll, "Analyze the selected branch's first-parent history back to its initial commit, taking every Nth commit as set in Sample every. This runs in the background and can be cancelled, but large histories may take substantial CPU time.");
        explain(respectGitIgnore, "Apply all repository and nested .gitignore rules. Changing this after analysis automatically reruns the last analysis mode. Dot-directories such as .github and .cache are always excluded.");
        explain(excludedTypes, "Shows manually excluded file types and directories plus active .gitignore rules. Select a manual exclusion to remove it; .gitignore entries are controlled by the checkbox.");
        explain(metric, "Choose physical LOC, RLOC excluding blank and comment-only lines, OpenAI source tokens using o200k_base, or Claude 4.8+ tokens (including Sonnet 5 and Fable 5), using ctok-java’s reconstructed 4.8+ family. Fixed message overhead is excluded. ctok does not model Opus 5’s free trailing ASCII whitespace. This switches the tree, treemap, graph, totals, and statistics.");
        controls.add(sampleLabel);
        controls.add(sampleEvery);
        controls.add(analyze);
        controls.add(analyzeAll);
        controls.add(respectGitIgnore);
        controls.add(excludedTypes);
        controls.add(metric);
        explain(xAxis, "Space the graph's points evenly, one step per analyzed commit, or place each commit at its commit time so quiet periods and bursts of activity show.");
        controls.add(xAxis);

        JPanel wrapper = new JPanel(new BorderLayout());
        wrapper.add(controls, BorderLayout.NORTH);
        explain(status, "Shows analysis progress, sampled commits, the selected metric total, and the latest commit, followed by RLOC/LOC percentage, OpenAI tokens (jtokkit o200k_base), Claude tokens (ctok-java reconstructed 4.8+ family, including Fable), and OpenAI/Claude percentage for the latest analyzed commit. Token totals sum per-file content counts and exclude fixed message overhead.");
        status.setBorder(BorderFactory.createEmptyBorder(0, 8, 6, 8));
        wrapper.add(status, BorderLayout.SOUTH);
        return wrapper;
    }

    private static void explain(JComponent component, String text) {
        component.setToolTipText("<html><div width='360'>" + text + "</div></html>");
        for (Component child : component.getComponents()) {
            if (child instanceof JComponent nested) explain(nested, text);
        }
    }

    /** One analyzer per project, so file metrics stay cached across analyses and working-tree refreshes. */
    private synchronized LocHistoryAnalyzer analyzer() throws GitCommandException {
        String basePath = project.getBasePath();
        if (basePath == null) throw new GitCommandException("This project has no local base directory");
        Path directory = projectDirectory(Path.of(basePath));
        if (analyzer == null || !directory.equals(analyzerDirectory)) {
            analyzer = new LocHistoryAnalyzer(directory);
            analyzerDirectory = directory;
        }
        return analyzer;
    }

    /**
     * Rider keeps a solution's IDE project in {@code <solution>/.idea/.idea.<Name>.dir}, which is usually
     * Git-ignored; analysis starts from the solution folder instead. Git then resolves its top level.
     */
    static Path projectDirectory(Path basePath) {
        Path normalized = basePath.toAbsolutePath().normalize();
        for (int i = 0; i < normalized.getNameCount(); i++) {
            if (normalized.getName(i).toString().equals(".idea")) {
                Path root = normalized.getRoot();
                return i == 0 ? root : root == null ? normalized.subpath(0, i) : root.resolve(normalized.subpath(0, i));
            }
        }
        return normalized;
    }

    private void loadBranches() {
        String selected = (String) branches.getSelectedItem();
        setBusy(true, "Finding Git branches…");
        ProgressManager.getInstance().run(new Task.Backgroundable(project, "Find Git Branches", false) {
            private List<String> found = List.of();
            private String current = "";
            private Exception failure;
            private boolean gitIgnoreFound;
            private List<GitIgnoreRule> loadedRules = List.of();

            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                try {
                    LocHistoryAnalyzer analyzer = analyzer();
                    AnalysisProgress progress = adapt(indicator);
                    found = analyzer.branches(progress);
                    current = analyzer.currentBranch(progress);
                    gitIgnoreFound = analyzer.hasGitIgnore();
                    loadedRules = analyzer.gitIgnoreRules();
                } catch (Exception e) {
                    failure = e;
                }
            }

            @Override
            public void onFinished() {
                if (project.isDisposed()) return;
                if (failure != null) {
                    setBusy(false, "Could not refresh Git branches: " + failure.getMessage());
                    return;
                }
                branches.removeAllItems();
                respectGitIgnore.setVisible(gitIgnoreFound);
                gitIgnoreRules = loadedRules;
                refreshExcludedTypesDropdown();
                // A detached HEAD, common in CI and mirrored checkouts, is analyzed as HEAD.
                List<String> choices = current.isEmpty()
                        ? java.util.stream.Stream.concat(java.util.stream.Stream.of("HEAD"), found.stream()).toList()
                        : found;
                choices.forEach(branches::addItem);
                if (selected != null && choices.contains(selected)) branches.setSelectedItem(selected);
                else if (current.isEmpty()) branches.setSelectedItem("HEAD");
                else if (found.contains(current)) branches.setSelectedItem(current);
                if (choices.isEmpty()) {
                    setBusy(false, "No branches with commits found");
                } else if (current.isEmpty()) {
                    setBusy(false, "Detached HEAD selected; " + found.size() + " branches found. Click Analyze.");
                } else {
                    setBusy(false, found.size() + " branches found. Choose one and click Analyze.");
                }
            }
        });
    }

    private void analyzeSelectedBranch() {
        startAnalysis(false);
    }

    private void analyzeEntireBranch() {
        startAnalysis(true);
    }

    private void startAnalysis(boolean allCommits) {
        String branch = (String) branches.getSelectedItem();
        if (branch == null) return;
        int limit = (Integer) maximumCommits.getValue();
        int stride = (Integer) sampleEvery.getValue();
        boolean useGitIgnore = respectGitIgnore.isVisible() && respectGitIgnore.isSelected();
        PathExclusions exclusions = currentExclusions();
        setBusy(true, (allCommits ? "Analyzing complete history of " : "Analyzing ") + branch
                + (allCommits && stride > 1 ? ", sampling every " + stride + " commits" : "") + "…");

        ProgressManager.getInstance().run(new Task.Backgroundable(project,
                allCommits ? "Analyze Complete LOC History" : "Analyze LOC History", true) {
            private HistoryResult loaded;
            private HistoryResult committed;
            private String revision;
            private Exception failure;

            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                try {
                    LocHistoryAnalyzer analyzer = analyzer();
                    committed = allCommits
                            ? analyzer.analyzeAll(branch, stride, useGitIgnore, exclusions, adapt(indicator))
                            : analyzer.analyze(branch, limit, stride, useGitIgnore, exclusions, adapt(indicator));
                    revision = analyzer.workingTreeRevision(adapt(indicator));
                    loaded = analyzer.appendWorkingTree(committed, exclusions, adapt(indicator));
                } catch (Exception e) {
                    failure = e;
                }
            }

            @Override
            public void onFinished() {
                if (failure != null) {
                    setBusy(false, "Analysis failed: " + failure.getMessage());
                    return;
                }
                rawResult = loaded;
                committedResult = committed;
                workingTreeRevision = revision;
                lastAnalysisAll = allCommits;
                analyzedExclusions = exclusions;
                fileNames.clear();
                visualResult = applyTypeExclusions(loaded);
                result = applyExclusions(loaded);
                if (allCommits) maximumCommits.setValue(Math.max(1, committed.snapshots().size()));
                diffFrom = null;
                diffTo = null;
                chart.clearRange();
                if (loaded.snapshots().isEmpty()) {
                    setBusy(false, "No commits found on " + branch);
                    return;
                }
                refreshVisuals();
                setBusy(false, summaryText());
                // Something skipped by this analysis was included again while it ran.
                if (!currentExclusions().excludesAllOf(exclusions)) startAnalysis(allCommits);
            }
        });
    }

    private PathExclusions currentExclusions() {
        return new PathExclusions(excludedDirectories, excludedExtensions);
    }

    private void refreshWorkingTree() {
        if (busy || refreshingWorkingTree || committedResult == null || project.isDisposed()) return;
        if (System.currentTimeMillis() < nextWorkingTreeCheck) return;
        refreshingWorkingTree = true;
        HistoryResult history = committedResult;
        String previousRevision = workingTreeRevision;
        PathExclusions exclusions = analyzedExclusions;
        ProgressManager.getInstance().run(new Task.Backgroundable(project, "Refresh Local LOC History", false) {
            private HistoryResult updated;
            private String revision;
            private Exception failure;
            private boolean headChanged;

            @Override public void run(@NotNull ProgressIndicator indicator) {
                try {
                    LocHistoryAnalyzer analyzer = analyzer();
                    long started = System.currentTimeMillis();
                    revision = analyzer.workingTreeRevision(adapt(indicator));
                    long finished = System.currentTimeMillis();
                    nextWorkingTreeCheck = finished + 4 * (finished - started);
                    if (revision.equals(previousRevision)) return;
                    headChanged = previousRevision != null &&
                            !revision.lines().findFirst().equals(previousRevision.lines().findFirst());
                    if (!headChanged) updated = analyzer.appendWorkingTree(history, exclusions, adapt(indicator));
                } catch (Exception e) { failure = e; }
            }

            @Override public void onFinished() {
                refreshingWorkingTree = false;
                if (project.isDisposed() || busy || committedResult != history) return;
                if (failure != null) {
                    status.setText("Local refresh failed: " + failure.getMessage());
                    return;
                }
                if (headChanged) { startAnalysis(lastAnalysisAll); return; }
                if (updated == null) return;
                workingTreeRevision = revision;
                rawResult = updated;
                visualResult = applyTypeExclusions(updated);
                result = applyExclusions(updated);
                diffFrom = null;
                diffTo = null;
                chart.clearRange();
                refreshVisuals();
            }
        });
    }

    private void selectionChanged(TreeSelectionEvent event) {
        if (result == null) return;
        Object selected = tree.getLastSelectedPathComponent();
        if (selected instanceof DefaultMutableTreeNode node && node.getUserObject() instanceof PathNode path) {
            showHistory(path);
        }
    }

    /**
     * Counted paths show their history with every exclusion applied. An excluded folder shows its own
     * history, which no total includes, if it was counted before it was excluded. A file's graph follows
     * the file across renames once Git has listed its earlier names.
     */
    private void showHistory(PathNode node) {
        if (result == null) return;
        int request = ++fileNamesRequest; // Stops any rename lookup for the previous selection.
        if (!node.file() && excludedDirectories.contains(node.path())) {
            if (analyzedExclusions.excludesDirectory(node.path())) {
                chart.showMessage(node.path() + " [excluded]",
                        "Excluded folders are not counted. Include it again to analyze its history.");
            } else {
                chart.showSeries(visualResult.snapshots(), node, " [excluded, not in totals]");
            }
            return;
        }
        List<String> names = node.file() ? fileNames.get(node.path()) : null;
        chart.showSeries(result.snapshots(), node, "", names == null ? List.of(node.path()) : names);
        if (node.file() && names == null) followRenames(node, request);
    }

    /** Looks up a file's earlier names in the background, then redraws its graph if it is still shown. */
    private void followRenames(PathNode node, int request) {
        String tip = latestCommit();
        if (tip == null) return;
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            List<String> names;
            try {
                // A newer selection makes this lookup obsolete and stops its Git commands.
                names = analyzer().fileNames(node.path(), tip, new AnalysisProgress() {
                    @Override public boolean isCancelled() { return request != fileNamesRequest; }
                });
            } catch (Exception e) {
                return; // The graph keeps the file's own name.
            }
            SwingUtilities.invokeLater(() -> {
                if (project.isDisposed() || !tip.equals(latestCommit())) return;
                fileNames.put(node.path(), names);
                if (request == fileNamesRequest) chart.showSeries(result.snapshots(), node, "", names);
            });
        });
    }

    /**
     * Opens a double-clicked file in the editor and focuses it, as the Project view does. Paths are relative
     * to the repository's top level; a file that only exists in history cannot be opened.
     */
    private void openInEditor(PathNode node) {
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            VirtualFile file;
            try {
                Path path = analyzer().topLevel(AnalysisProgress.NONE).resolve(node.path());
                file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path);
            } catch (Exception e) {
                file = null;
            }
            VirtualFile found = file;
            ApplicationManager.getApplication().invokeLater(() -> {
                if (found != null && found.isValid() && !found.isDirectory()) {
                    FileEditorManager.getInstance(project).openFile(found, true);
                } else if (!busy) {
                    status.setText(node.path() + " is not in the working tree, so it cannot be opened.");
                }
            }, project.getDisposed());
        });
    }

    private String latestCommit() {
        return committedResult == null || committedResult.snapshots().isEmpty() ? null
                : committedResult.snapshots().getLast().commit().hash();
    }

    private void setBusy(boolean busy, String message) {
        this.busy = busy;
        analyze.setEnabled(!busy && branches.getItemCount() > 0);
        analyzeAll.setEnabled(!busy && branches.getItemCount() > 0);
        branches.setEnabled(!busy);
        refreshBranches.setEnabled(!busy);
        maximumCommits.setEnabled(!busy);
        sampleEvery.setEnabled(!busy);
        respectGitIgnore.setEnabled(!busy);
        excludedTypes.setEnabled(!busy);
        status.setText(message);
    }

    private void maybeShowTreeMenu(MouseEvent event) {
        if (!event.isPopupTrigger()) return;
        TreePath selection = tree.getPathForLocation(event.getX(), event.getY());
        if (selection == null) return;
        tree.setSelectionPath(selection);
        Object value = ((DefaultMutableTreeNode) selection.getLastPathComponent()).getUserObject();
        if (!(value instanceof PathNode node) || (!node.file() && node.path().isEmpty())) return;
        JPopupMenu menu = new JPopupMenu();
        JMenuItem exclude = new JMenuItem(exclusionActionLabel(
                node, !node.file() && excludedDirectories.contains(node.path())));
        exclude.addActionListener(ignored -> excludeFileType(node));
        menu.add(exclude);
        menu.show(tree, event.getX(), event.getY());
    }

    private void excludeFileType(PathNode node) {
        boolean changed;
        if (node.file()) {
            changed = excludedExtensions.add(extensionOf(node.path()));
        } else if (excludedDirectories.contains(node.path())) {
            changed = excludedDirectories.remove(node.path());
        } else {
            changed = excludedDirectories.add(node.path());
        }
        if (changed) {
            refreshExcludedTypesDropdown();
            // After excluding a folder, select its parent: the graph then shows the total without it.
            String path = node.path();
            String parent = path.lastIndexOf('/') < 0 ? "" : path.substring(0, path.lastIndexOf('/'));
            exclusionsChanged(node.file() ? "" : excludedDirectories.contains(path) ? parent : path);
        }
    }

    /**
     * Excluding only filters results that are already counted. Including something the last analysis
     * skipped reruns it; files counted before come from the analyzer's cache.
     */
    private void exclusionsChanged(String preferredPath) {
        // Saved per project, so the next IDE session skips the same files from its first analysis.
        PropertiesComponent.getInstance(project).setValue(ExclusionSettings.KEY,
                ExclusionSettings.write(excludedDirectories, excludedExtensions), "");
        if (rawResult != null && !busy && !currentExclusions().excludesAllOf(analyzedExclusions)) {
            startAnalysis(lastAnalysisAll);
        } else {
            applyExclusionsAndRefresh(preferredPath);
        }
    }

    private void removeSelectedExclusion() {
        if (updatingExcludedTypes || excludedTypes.getSelectedIndex() <= 0) return;
        String selected = (String) excludedTypes.getSelectedItem();
        if (selected.startsWith("Remove type: ")) {
            String label = selected.substring("Remove type: ".length());
            excludedExtensions.remove("files without an extension".equals(label) ? "" : label.substring(2));
        } else if (selected.startsWith("Remove directory: ")) {
            excludedDirectories.remove(selected.substring("Remove directory: ".length()));
        } else {
            updatingExcludedTypes = true;
            excludedTypes.setSelectedIndex(0);
            updatingExcludedTypes = false;
            return;
        }
        refreshExcludedTypesDropdown();
        exclusionsChanged("");
    }

    private void refreshExcludedTypesDropdown() {
        updatingExcludedTypes = true;
        excludedTypes.removeAllItems();
        int manualCount = excludedExtensions.size() + excludedDirectories.size();
        int ruleCount = respectGitIgnore.isSelected() ? gitIgnoreRules.size() : 0;
        excludedTypes.addItem("Excluded: " + (manualCount + ruleCount) +
                " (manual " + manualCount + " + .gitignore " + ruleCount + ")");
        for (String extension : excludedExtensions) {
            excludedTypes.addItem("Remove type: " + (extension.isEmpty() ? "files without an extension" : "*." + extension));
        }
        for (String directory : excludedDirectories) excludedTypes.addItem("Remove directory: " + directory);
        excludedTypes.addItem("──────── .gitignore rules ────────");
        if (gitIgnoreRules.isEmpty()) excludedTypes.addItem("  (no exclusion rules found)");
        else gitIgnoreRules.forEach(rule -> excludedTypes.addItem("  " + rule.displayText()));
        excludedTypes.setSelectedIndex(0);
        updatingExcludedTypes = false;
    }

    private void applyExclusionsAndRefresh(String preferredPath) {
        if (rawResult == null) return;
        visualResult = applyTypeExclusions(rawResult);
        result = applyExclusions(rawResult);
        diffFrom = null;
        diffTo = null;
        chart.clearRange();
        refreshVisuals();
        selectTreePath(preferredPath);
    }

    private void selectTreePath(String path) {
        Object rootValue = tree.getModel().getRoot();
        if (!(rootValue instanceof DefaultMutableTreeNode root)) return;
        java.util.Enumeration<?> nodes = root.breadthFirstEnumeration();
        while (nodes.hasMoreElements()) {
            Object candidate = nodes.nextElement();
            if (candidate instanceof DefaultMutableTreeNode node && node.getUserObject() instanceof PathNode value
                    && value.path().equals(path)) {
                tree.setSelectionPath(new TreePath(node.getPath()));
                tree.scrollPathToVisible(new TreePath(node.getPath()));
                return;
            }
        }
    }

    private HistoryResult applyExclusions(HistoryResult source) {
        HistoryResult typeFiltered = applyTypeExclusions(source);
        if (excludedDirectories.isEmpty()) return typeFiltered;
        List<LocSnapshot> snapshots = typeFiltered.snapshots().stream().map(snapshot -> {
            LinkedHashMap<String, dev.lochistory.model.FileMetrics> included = new LinkedHashMap<>();
            snapshot.metricsByFile().forEach((path, metrics) -> {
                boolean excluded = excludedDirectories.stream()
                        .anyMatch(directory -> path.equals(directory) || path.startsWith(directory + "/"));
                if (!excluded) included.put(path, metrics);
            });
            return new LocSnapshot(snapshot.commit(), included);
        }).toList();
        return new HistoryResult(source.branch(), snapshots);
    }

    private HistoryResult applyTypeExclusions(HistoryResult source) {
        if (excludedExtensions.isEmpty()) return source;
        List<LocSnapshot> snapshots = source.snapshots().stream().map(snapshot -> {
            LinkedHashMap<String, dev.lochistory.model.FileMetrics> included = new LinkedHashMap<>();
            snapshot.metricsByFile().forEach((path, metrics) -> {
                if (!excludedExtensions.contains(extensionOf(path))) included.put(path, metrics);
            });
            return new LocSnapshot(snapshot.commit(), included);
        }).toList();
        return new HistoryResult(source.branch(), snapshots);
    }

    static String fileTypeLabel(String path) {
        String extension = extensionOf(path);
        return extension.isEmpty() ? "files without an extension" : "*." + extension;
    }

    static String exclusionActionLabel(PathNode node, boolean currentlyExcluded) {
        if (node.file()) return "Exclude file type " + fileTypeLabel(node.path());
        return (currentlyExcluded ? "Include directory " : "Exclude directory ") + node.path();
    }

    private static String extensionOf(String path) {
        return PathExclusions.extensionOf(path);
    }

    private CountingMetric selectedMetric() { return (CountingMetric) metric.getSelectedItem(); }

    private void refreshVisuals() {
        if (result == null || result.snapshots().isEmpty()) return;
        CountingMetric selected = selectedMetric();
        LocSnapshot latest = result.snapshots().get(result.snapshots().size() - 1);
        LocSnapshot visualLatest = visualResult.snapshots().get(visualResult.snapshots().size() - 1);
        DefaultMutableTreeNode root = LocTreeBuilder.build(latest, visualLatest, selected, excludedDirectories,
                analyzedExclusions::excludesDirectory);
        tree.setModel(new javax.swing.tree.DefaultTreeModel(root));
        if (diffFrom != null && diffTo != null) treemap.showDiff(diffFrom, diffTo, selected);
        else treemap.showSnapshot(latest, selected);
        tree.setSelectionRow(0);
        tree.expandRow(0);
        if (!busy) status.setText(summaryText());
    }

    private String summaryText() {
        LocSnapshot latest = result.snapshots().get(result.snapshots().size() - 1);
        CountingMetric selected = selectedMetric();
        boolean local = latest.commit().hash().equals("WORKTREE");
        return (result.snapshots().size() - (local ? 1 : 0)) + " commits" + (local ? " + working tree" : "") + " · " +
                String.format("%,d %s at %s · RLOC/LOC: %.1f%% · OpenAI tokens: %,d · %s: %,d · OpenAI/Claude: %.1f%%",
                        latest.linesFor("", false, selected), selected, latest.commit().shortHash(),
                        latest.percentage(CountingMetric.RLOC, CountingMetric.LOC),
                        latest.linesFor("", false, CountingMetric.OPENAI_TOKENS),
                        CountingMetric.CLAUDE_TOKENS, latest.linesFor("", false, CountingMetric.CLAUDE_TOKENS),
                        latest.percentage(CountingMetric.OPENAI_TOKENS, CountingMetric.CLAUDE_TOKENS));
    }

    private static AnalysisProgress adapt(ProgressIndicator indicator) {
        return new AnalysisProgress() {
            @Override
            public void update(double fraction, String message) {
                indicator.setIndeterminate(false);
                indicator.setFraction(fraction);
                indicator.setText2(message);
            }

            @Override
            public boolean isCancelled() {
                return indicator.isCanceled();
            }
        };
    }

    private static final class RunGreenButton extends JButton {
        private static final Color RUN_GREEN = JBColor.namedColor(
                "RunWidget.runIconColor", new JBColor(new Color(53, 153, 74), new Color(73, 156, 84)));

        private boolean highlighted = true;

        private RunGreenButton(String text) {
            super(text);
            setOpaque(false);
            setContentAreaFilled(false);
            setForeground(Color.WHITE);
        }

        private void clearHighlight() {
            if (!highlighted) return;
            highlighted = false;
            setContentAreaFilled(true);
            Color normalForeground = UIManager.getColor("Button.foreground");
            if (normalForeground != null) setForeground(normalForeground);
            repaint();
        }

        @Override
        protected void paintComponent(Graphics graphics) {
            if (!highlighted) {
                super.paintComponent(graphics);
                return;
            }
            Graphics2D g = (Graphics2D) graphics.create();
            try {
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                Color color = getModel().isPressed() ? RUN_GREEN.darker()
                        : getModel().isRollover() ? RUN_GREEN.brighter() : RUN_GREEN;
                g.setColor(isEnabled() ? color : new JBColor(new Color(145, 165, 149), new Color(72, 86, 75)));
                int inset = 3;
                g.fillRoundRect(inset, inset, Math.max(0, getWidth() - inset * 2),
                        Math.max(0, getHeight() - inset * 2), 7, 7);
            } finally {
                g.dispose();
            }
            super.paintComponent(graphics);
        }
    }
}
