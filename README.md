# LOC History Visualizer for CLion and Rider

Track LOC, RLOC, OpenAI tokens, and Claude tokens across Git commits and branches with a file/folder treemap, history graph, range diffs, exclusions, and a headless CI reporter. It works in CLion, in Rider (including Unreal Engine projects), and in other JetBrains IDEs from 2025.3 on.

## Run it

To install it with automatic updates, open **Settings → Plugins → ⚙ → Manage Plugin Repositories** in CLion, Rider, or another JetBrains IDE and add:

```text
https://github.com/clemensrunge/loc-history-visualizer/releases/latest/download/updatePlugins.xml
```

Then search the **Marketplace** tab for **LOC History Visualizer** and install it. New releases appear under **Updates**. A ZIP installed through **⚙ → Install Plugin from Disk** also works, but the IDE cannot update it and shows a "Cannot update plugin" warning; see [Fix the "Cannot update plugin" warning](#fix-the-cannot-update-plugin-warning).

Open a Git project, choose **View → Tool Windows → LOC History**, then click **Analyze**. In smaller repositories, **Analyze All** covers the complete history.

To run a development CLion instance instead (requires JDK 21 and Git):

```bash
./gradlew runIde
```

| Full repository view | Commit-range diff |
|---|---|
| ![LOC tree, treemap, and history graph](pictures/loc-vis-full.jpg) | ![LOC changes between selected commits](pictures/loc-vis-diff.jpg) |

### Fix the "Cannot update plugin" warning

JetBrains IDEs record where each plugin was installed from and update it only from there. A plugin installed from a ZIP has no such source, so the IDE shows this warning, typically after an IDE update that carried the plugin over:

> Cannot update plugin. Unable to identify where LOC History Visualizer was installed from. Choose where it came from to receive updates.

To fix it:

1. Open **Settings → Plugins → ⚙ → Manage Plugin Repositories**, click **+**, enter the repository URL from above, and click **OK**. Only configured repositories can be chosen as an update source, so add it first.
2. Click **Choose where to get updates from**, either in the notification or on the plugin's page under **Settings → Plugins**, and select that repository.
3. If a newer release exists, **LOC History Visualizer** now shows an **Update** button under **Settings → Plugins → Installed**. Click it, then restart the IDE.

The repository setting belongs to the IDE version's configuration. If the warning comes back after a later IDE update, check that the repository is still listed in step 1.

## What it does

- Analyzes local and remote branch history without checking out or changing the working tree.
- **Analyze** samples a configurable number of first-parent commits; **Analyze All** walks back to the initial commit and fills in the discovered commit count. Both take every Nth commit as set in **Sample every**.
- Offers a counting dropdown for physical **LOC**, **RLOC** (nonblank, non-comment lines), **OpenAI tokens**, and **Claude 4.8+ tokens** (tokenizer details in the tooltip). Switching updates all views and statistics without rerunning analysis.
- Shows aggregate counts in a folder tree, file-type-colored squarified treemap, and interactive history graph.
- Click a file or folder in the tree or treemap to graph its history; double-click a file to open it in the editor.
- Displays commit count and selected metric total, followed by the RLOC/LOC percentage, OpenAI and Claude token totals, and OpenAI/Claude percentage on the second header line.
- Uses rounded Y-axis scales, grid lines, responsive tooltips, date ticks, and a commit-snapping hover guide.
- The **X axis** dropdown spaces the graph's points evenly per analyzed commit, or places each commit at its commit time so quiet periods and bursts of activity show.
- A file's graph follows the file across renames and folder moves, such as a renamed module; the tooltip names the file as it was then.
- Drag between commits in the graph to show an absolute-change treemap. Additions retain their file-type color; removals use its desaturated form. Tooltips show signed changes and resulting totals.
- Right-click a file to exclude its complete file type from every snapshot and statistic.
- Right-click a folder to exclude it from counts, graphs, and the treemap, so the remaining code fills the treemap. The tree keeps a collapsed `[excluded]` entry: select it to graph the excluded folder's own history, or right-click it to include the folder again.
- Excluded folders and file types are skipped from the next analysis on, without being read, which makes excluding a large folder also speed analysis up. Their tree entry then reads *not counted*; including one again reruns the analysis, reusing every count already made.
- Manual exclusions are saved per project in the IDE's workspace settings (not shared through Git), so they also apply to the first analysis after a restart.
- Lists manual exclusions and `.gitignore` rules in the toolbar dropdown. Selecting a manual entry removes that exclusion.
- Respects root and nested `.gitignore` rules by default. Toggling this setting reruns the previous analysis mode so every view stays consistent.
- Always omits dot-directories such as `.git`, `.github`, `.idea`, and `.cache`.
- Always omits Unreal Engine's generated `Binaries`, `Intermediate`, `Saved`, and `DerivedDataCache` folders, including those inside plugins.
- Skips binary files, Git LFS pointer files, and files larger than 16 MiB. Common binary formats such as `.uasset`, `.umap`, images, audio, and libraries are skipped without being read. Other files are binary when Git would treat them so: a NUL byte in their first 8,000 bytes or a `-diff`/`binary` attribute.
- Performs analysis in a cancellable background task. Each file version is read once through a single Git process and measured in parallel, and later commits only process the files they change.

## Unreal Engine projects in Rider

Open the `.uproject` or `.sln` in Rider as usual. The tool window analyzes the Git repository that contains the project, even when the repository root is above the `.uproject` folder.

- Source, `Build.cs`/`Target.cs`, `.ini` configuration, `.uproject`/`.uplugin`, and shaders (`.usf`, `.ush`, `.hlsl`) are counted. RLOC also recognizes comments in `.inl`, shader, `.ini` (`;`), PowerShell, and batch files.
- Assets in `Content` are binary and are not counted. Text exports stored beside them, such as `.txt` dumps of Blueprints, are counted; right-click `Content` in the tree to exclude it, which also makes analysis much faster.
- A detached HEAD is offered as **HEAD** in the branch list.
- Snapshots stay in the IDE's memory. When a long history of a large project would not fit, analysis stops with the number of commits that would, so you can raise **Sample every**.
- Working-tree checks only examine files that Git reports as changed, and slow repositories are checked less often.
- The plugin is Git-only. Perforce-only projects without a Git repository cannot be analyzed.

## Build

Build the installable plugin:

```bash
./gradlew buildPlugin
```

The ZIP is created under `build/distributions/`.

To compile against an IDE you already have installed instead of downloading CLion, pass its installation directory:

```bash
./gradlew buildPlugin -PplatformLocalPath="$LOCALAPPDATA/Programs/Rider"
```

Download a permanent, installable plugin ZIP from the repository's **Releases** page. Each release also carries the `updatePlugins.xml` plugin repository descriptor that IDEs poll for updates. Maintainers publish a release by pushing a tag that matches `pluginVersion` in `gradle.properties` (the build fails otherwise), for example:

```bash
git tag v0.10.1
git push origin v0.10.1
```

For development builds, open the repository's **Actions** tab, select a successful **Build plugin** run, and download the `loc-history-visualizer-plugin` artifact. Its archive contains the installable plugin ZIP.

## Run headless

In the IDE visualizer, an unclean working tree automatically adds a final **Working tree** point to the graph and supplies the latest tree and treemap totals. While the panel is open, local files are checked every five seconds. Committing or cleaning all local changes removes the point; there is no switch to disable it. Counts reflect files saved to disk, including non-ignored untracked files. When viewing another branch, this point still represents the currently checked-out working tree.

The standalone command-line analyzer uses the same Git-based counting engine without starting an IDE. A `--repo` path inside a repository analyzes the whole repository. It reads files directly from commits and does not check them out or modify the working tree. Build and run it with JDK 21 and Git:

```bash
./gradlew cliJar
java -jar build/libs/loc-history-visualizer-0.10.0-cli.jar \
  --repo . --branch HEAD --commits 100
```

By default it writes tab-separated records to standard output for the project, every directory, and every file at every analyzed commit. This is suitable for scripts, spreadsheets, databases, and monitoring tools. For example, running it on this repository at `v0.8.3` produces:

```text
branch	commit	timestamp	path	kind	rloc	loc	rloc_percent
HEAD	352f375ac51779b9bbc214f3ab5ad42e06f54503	2026-09-14T18:15:48Z	.	folder	1904	2147	88.68
HEAD	352f375ac51779b9bbc214f3ab5ad42e06f54503	2026-09-14T18:15:48Z	src	folder	1759	1946	90.39
HEAD	352f375ac51779b9bbc214f3ab5ad42e06f54503	2026-09-14T18:15:48Z	src/main/java/dev/lochistory/cli/LocHistoryCli.java	file	220	240	91.67
```

The final TSV row has `kind=summary` and contains project totals for the latest analyzed commit: RLOC, LOC, RLOC percentage, OpenAI tokens, and Claude tokens. It repeats that commit's `.` folder totals; it does not sum directory rows or historical snapshots.

For readable console output with aligned tables, use `--format text`. It includes the same history, folder totals, and metric summary as Markdown, and supports `--compare`:

```bash
java -jar build/libs/loc-history-visualizer-0.10.0-cli.jar \
  --repo . --branch HEAD --commits 1 --format text --quiet
java -jar build/libs/loc-history-visualizer-0.10.0-cli.jar \
  --repo . --branch HEAD --commits 1 --compare HEAD~1 --format text --quiet
```

Compare uncommitted local contents against `HEAD` with:

```bash
java -jar build/libs/loc-history-visualizer-0.10.0-cli.jar \
  --repo . --working-tree --quiet
```

Working-tree mode defaults to readable text and comparison against `HEAD`. Use `--compare REF` for another base or `--format markdown` for Markdown. It reads current disk contents, including staged and unstaged edits and non-ignored untracked files; deleted files are absent. It respects current ignore rules and the analyzer's directory exclusions, skips binary files and symlinks, and does not modify files or the Git index. Explicit `--format tsv` emits absolute working-tree counts without comparison deltas. History sampling options do not apply in this mode.

Generate a readable Markdown dashboard and compare the latest snapshot with a base ref:

Markdown ends with a summary of LOC, RLOC, OpenAI tokens, and Claude tokens. With `--compare`, the summary also includes the base counts and deltas (latest minus base) for each metric.

```bash
java -jar build/libs/loc-history-visualizer-0.10.0-cli.jar \
  --repo . --branch HEAD --compare origin/main \
  --format markdown --output LOC_HISTORY.md
```

Its output looks like this:

```markdown
# Lines of code history

## Current total

**2,147 LOC** at `352f375a` (delta from `3bf0893c`: **+7**)

## History

| Commit | Date | LOC | Change |
|---|---:|---:|---:|
| `b27881b1` | 2026-09-14 | 23 | — |
| `59c96c51` | 2026-09-14 | 2,136 | +2,113 |
| `3bf0893c` | 2026-09-14 | 2,140 | +4 |
| `352f375a` | 2026-09-14 | 2,147 | +7 |

## Latest folders

| Folder | LOC | Share | Delta |
|---|---:|---:|---:|
| `src` | 1,946 | 90.6% | 0 |
| `gradle` | 7 | 0.3% | 0 |
```

Useful options:

- `--list-branches` lists available local and remote refs.
- `--sample-every N` analyzes every Nth commit to cover a longer history with fewer snapshots.
- `--quiet` suppresses progress messages on standard error.
- `--output FILE` writes the report to a file instead of standard output.
- `--check FILE` compares freshly generated output with a tracked report. It exits with status `3` when that report is stale, making it useful as a CI check.

Other exit codes are `0` for success, `1` for Git or filesystem errors, and `2` for invalid arguments.

## CI integration

The included [GitHub Actions workflow](.github/workflows/loc-history.yml):

- Builds the headless analyzer.
- Adds LOC deltas to pull-request job summaries.
- Refreshes and commits `LOC_HISTORY.md` after pushes to `main` when the report changed.

The workflow checks out full history (`fetch-depth: 0`) so comparisons and complete reports are available.

The separate [plugin build workflow](.github/workflows/build-plugin.yml) runs tests and plugin configuration checks, builds the installable ZIP, and uploads it as a 90-day GitHub Actions artifact on pushes, pull requests, and manual runs. Pushing a `v*` tag additionally creates a GitHub Release with the installable ZIP and the `updatePlugins.xml` plugin repository descriptor as permanent release assets.

## Counting and exclusions

LOC counts every physical line in Git-tracked text files. RLOC removes blank and comment-only lines for common C/C++, JVM, JavaScript/TypeScript, scripting, SQL, and XML-style languages. Binary files are ignored.

OpenAI tokens are counted locally with [jtokkit](https://github.com/knuddelsgmbh/jtokkit), using the `o200k_base` encoding on each complete UTF-8 file, including comments, whitespace, and original line endings. Folder/project counts sum individual file token counts; filenames and chat request overhead are excluded. These counts apply to models using that encoding, and are not Anthropic counts. Unchanged Git blobs reuse their token counts across the analysis.

Claude tokens are counted offline with [ctok-java](https://github.com/clemensrunge/ctok-java), pinned at `6f9e38a4e4e02af4af66edfb3650f7294ddb8f82` under `vendor/ctok-java`. The single **Claude 4.8+ tokens** option uses `Ctok.forVersion("4.8").contentTokenCount(text)`, covering the pinned reconstruction’s shared family for Opus 4.8, Sonnet 5, and Fable 5, with fixed single-message overhead removed. This is an independent reconstruction, not an official Anthropic tokenizer. Each file is counted separately; family-specific leading boundaries and trailing-newline handling are preserved. Both providers use the same included file contents and exclusions. The pinned ctok reconstruction does not model Opus 5’s free trailing ASCII whitespace. The OpenAI/Claude statistic is OpenAI content tokens divided by Claude 4.8+ content tokens, multiplied by 100.

Counting metrics are stored by metric identity, and provider implementations share the `TokenCounter` interface. Both token metrics work in the tree, treemap, history graph, range diffs, and totals without rerunning analysis when switching the dropdown.

Analysis reads immutable commits through the Git CLI; it never modifies the checkout. In addition to dot-directories, common generated/vendor directories such as `build`, `out`, `target`, `node_modules`, `vendor`, `dist`, `.gradle`, and `cmake-build-*` are excluded by default.

The implementation does not depend on CLion C/C++ PSI APIs, so it can count every text language and works with both Nova and Classic language engines.

## License

LOC History Visualizer is licensed under the [MIT License](LICENSE), copyright © 2026 Clemens Runge.

This project bundles [jtokkit 1.1.0](https://github.com/knuddelsgmbh/jtokkit/tree/1.1.0), licensed under the [MIT License](licenses/jtokkit-LICENSE.txt), copyright © 2023 Knuddels, Philip Müller. The full project and jtokkit license notices are included under `META-INF/licenses/` in both the plugin JAR and standalone CLI JAR.

The project also bundles [ctok-java 1.3.0-java.1](https://github.com/clemensrunge/ctok-java), a Java port of Sander Land’s ctok. Its [MIT license](vendor/ctok-java/LICENSE) retains copyright © 2026 Sander Land and © 2026 Clemens Runge. Its [attribution notice](vendor/ctok-java/NOTICE) and [provenance metadata](vendor/ctok-java/PROVENANCE.json) are bundled under `META-INF/licenses/ctok/` in the dependency JAR and standalone CLI JAR.
