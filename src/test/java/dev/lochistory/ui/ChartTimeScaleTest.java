package dev.lochistory.ui;

import dev.lochistory.model.CommitInfo;
import dev.lochistory.model.CountingMetric;
import dev.lochistory.model.FileMetrics;
import dev.lochistory.model.LocSnapshot;
import org.junit.jupiter.api.Test;

import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ChartTimeScaleTest {
    // The plot starts 82 px from the left and ends 18 px before the right edge: 1,000 px wide here.
    private static final int WIDTH = 1100;
    private static final int PLOT_LEFT = 82;

    @Test void placesCommitsByTimeOrEvenly() {
        LocChartPanel chart = chart(List.of(at(0, "first"), at(1, "second"), at(10, "third")));
        // One tenth into the plot is where "second" lies in time; evenly spaced it sits at one half.
        assertTrue(tooltipAt(chart, PLOT_LEFT + 100).contains("first"));
        chart.setTimeScale(true);
        assertTrue(tooltipAt(chart, PLOT_LEFT + 100).contains("second"));
        assertTrue(tooltipAt(chart, PLOT_LEFT + 500).contains("second"));
        assertTrue(tooltipAt(chart, PLOT_LEFT + 900).contains("third"));
        paint(chart);
        chart.setTimeScale(false);
        assertTrue(tooltipAt(chart, PLOT_LEFT + 500).contains("second"));
    }

    @Test void timeScaleToleratesEqualAndBackwardCommitTimes() {
        LocChartPanel chart = chart(List.of(at(5, "first"), at(2, "skewed"), at(5, "same")));
        chart.setTimeScale(true);
        paint(chart); // All commits share one time, so the points stay evenly spaced.
        assertTrue(tooltipAt(chart, PLOT_LEFT + 500).contains("skewed"));
        chart.showSeries(List.of(at(3, "only")), node());
        paint(chart);
        assertTrue(tooltipAt(chart, PLOT_LEFT).contains("only"));
    }

    @Test void fileGraphFollowsEarlierNames() {
        var before = new LocSnapshot(new CommitInfo("aaaaaaaaaa", Instant.EPOCH, "before"),
                Map.of("Source/Legacy/Player.cpp", new FileMetrics(4, 3)));
        var after = new LocSnapshot(new CommitInfo("bbbbbbbbbb", Instant.EPOCH.plusSeconds(60), "after"),
                Map.of("Source/Game/Player.cpp", new FileMetrics(5, 4)));
        var file = new PathNode("Player.cpp", "Source/Game/Player.cpp", true, 5, 4, 5, CountingMetric.LOC);
        LocChartPanel chart = new LocChartPanel();
        chart.setSize(WIDTH, 300);
        chart.showSeries(List.of(before, after), file);
        assertTrue(tooltipAt(chart, PLOT_LEFT).startsWith("<html><b>0 LOC"), tooltipAt(chart, PLOT_LEFT));
        chart.showSeries(List.of(before, after), file, "", List.of("Source/Game/Player.cpp", "Source/Legacy/Player.cpp"));
        paint(chart);
        String first = tooltipAt(chart, PLOT_LEFT);
        assertTrue(first.startsWith("<html><b>4 LOC") && first.contains("as Source/Legacy/Player.cpp"), first);
        String last = tooltipAt(chart, PLOT_LEFT + 1000);
        assertTrue(last.startsWith("<html><b>5 LOC") && !last.contains(" as "), last);
    }

    private static LocChartPanel chart(List<LocSnapshot> snapshots) {
        LocChartPanel chart = new LocChartPanel();
        chart.setSize(WIDTH, 300);
        chart.showSeries(snapshots, node());
        return chart;
    }

    private static PathNode node() {
        return new PathNode("Project", "", false, 0, 0, 0, CountingMetric.LOC);
    }

    private static String tooltipAt(LocChartPanel chart, int x) {
        return chart.getToolTipText(new MouseEvent(chart, MouseEvent.MOUSE_MOVED, 0, 0, x, 150, 0, false));
    }

    private static void paint(LocChartPanel chart) {
        var image = new BufferedImage(WIDTH, 300, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        try { chart.paint(graphics); } finally { graphics.dispose(); }
    }

    private static LocSnapshot at(int day, String subject) {
        Instant time = Instant.parse("2026-01-01T00:00:00Z").plus(Duration.ofDays(day));
        return new LocSnapshot(new CommitInfo(Integer.toHexString(subject.hashCode()) + "00000000", time, subject),
                Map.of("a.cpp", new FileMetrics(4, 3)));
    }
}
