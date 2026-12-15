package dev.lochistory.ui;

import dev.lochistory.model.CommitInfo;
import dev.lochistory.model.CountingMetric;
import dev.lochistory.model.FileMetrics;
import dev.lochistory.model.LocSnapshot;
import org.junit.jupiter.api.Test;

import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TreemapClicksTest {
    // One file fills the treemap below its folder's 19-pixel header.
    private static final int FILE_X = 200, FILE_Y = 150, FOLDER_X = 100, FOLDER_Y = 12;

    @Test void singleClicksSelectAndDoubleClicksOpenFiles() {
        var panel = new LocTreemapPanel();
        panel.setSize(620, 330);
        panel.showSnapshot(new LocSnapshot(new CommitInfo("0123456789", Instant.EPOCH, "test"), Map.of(
                "src/a.txt", new FileMetrics(Map.of(CountingMetric.LOC, 4, CountingMetric.RLOC, 3,
                        CountingMetric.OPENAI_TOKENS, 9, CountingMetric.CLAUDE_TOKENS, 9)))), CountingMetric.RLOC);
        var image = new BufferedImage(620, 330, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        try { panel.paint(graphics); } finally { graphics.dispose(); }
        List<String> selected = new ArrayList<>();
        List<String> opened = new ArrayList<>();
        panel.setSelectionListener(node -> selected.add(node.path()));
        panel.setOpenListener(node -> opened.add(node.path()));

        click(panel, FILE_X, FILE_Y, 1);
        assertEquals(List.of("src/a.txt"), selected);
        assertEquals(List.of(), opened, "a single click stays in the tool window");
        click(panel, FILE_X, FILE_Y, 2); // The second click of a double-click.
        assertEquals(List.of("src/a.txt"), selected);
        assertEquals(List.of("src/a.txt"), opened);

        click(panel, FOLDER_X, FOLDER_Y, 1);
        click(panel, FOLDER_X, FOLDER_Y, 2);
        assertEquals(List.of("src/a.txt", "src"), selected);
        assertEquals(List.of("src/a.txt"), opened, "folders do not open");

        assertTrue(tooltip(panel, FILE_X, FILE_Y).contains("Double-click to open"));
        assertFalse(tooltip(panel, FOLDER_X, FOLDER_Y).contains("Double-click"));
    }

    private static void click(LocTreemapPanel panel, int x, int y, int count) {
        panel.dispatchEvent(new MouseEvent(panel, MouseEvent.MOUSE_CLICKED, 0, 0, x, y, count, false, MouseEvent.BUTTON1));
    }

    private static String tooltip(LocTreemapPanel panel, int x, int y) {
        return panel.getToolTipText(new MouseEvent(panel, MouseEvent.MOUSE_MOVED, 0, 0, x, y, 0, false));
    }
}
