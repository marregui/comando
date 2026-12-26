package dev.marregui.comando.ui.kit.theme;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import javax.swing.JLabel;
import javax.swing.UIManager;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// [Tint] and [Ground] choices recolour comando live, and every tint reads on every ground.
/// - A tooltip's edge is the reports' bar in the tint chosen, over a ground no tint changes.
/// - Choosing a tint tells every listener once; a stopped listener hears no more.
/// - Every tint reads on every ground, and attention stays treasure gold.
/// - An unknown ground name is graphite; a ground chosen moves the ground and the table-head band and tells tint
///   listeners.
class TooltipTintTest {

    @AfterEach
    void defaultTint() {
        Theme.tint(Tint.TREASURE);
    }

    /// [TintBarBorder] insets text clear of its bar and paints the bar's top in the tint's highlight, following a
    /// change from CHAMPAGNE to ELECTRIC_BLUE, while `ToolTip.background` stays.
    @Test
    void aTooltipsEdgeIsTheReportsBarInTheTintChosenOnTheTranscriptsGround() {
        final TintBarBorder border = new TintBarBorder();
        assertThat(border.getBorderInsets(new JLabel()).left).as("clear of the bar").isGreaterThan(TintBarBorder.BAR);
        Theme.tint(Tint.CHAMPAGNE);
        final BufferedImage img = new BufferedImage(40, 20, BufferedImage.TYPE_INT_RGB);
        final Graphics2D g = img.createGraphics();
        border.paintBorder(new JLabel(), g, 0, 0, 40, 20);
        g.dispose();
        assertThat(img.getRGB(1, 0) & 0xFFFFFF).as("the bar's top")
                .isEqualTo(Tint.CHAMPAGNE.highlight.getRGB() & 0xFFFFFF);
        final Color ground = UIManager.getColor("ToolTip.background");
        Theme.tint(Tint.ELECTRIC_BLUE);
        assertThat(UIManager.getColor("ToolTip.background")).as("the ground is no tint's: a choice leaves it")
                .isEqualTo(ground);
        final BufferedImage blue = new BufferedImage(40, 20, BufferedImage.TYPE_INT_RGB);
        final Graphics2D b = blue.createGraphics();
        border.paintBorder(new JLabel(), b, 0, 0, 40, 20);
        b.dispose();
        assertThat(blue.getRGB(1, 0) & 0xFFFFFF).as("a tint that is no gold")
                .isEqualTo(Tint.ELECTRIC_BLUE.highlight.getRGB() & 0xFFFFFF);
    }

    /// Choosing the same tint twice notifies once, and after the returned stop runs a further choice is not heard.
    @Test
    void choosingATintTellsEveryListenerOnceAndAStoppedOneNoMore() {
        final List<String> heard = new ArrayList<>();
        final Runnable stop = Theme.onTint(() -> heard.add(Theme.tint().name()));
        Theme.tint(Tint.YELLOW);
        Theme.tint(Tint.YELLOW);
        stop.run();
        Theme.tint(Tint.CHAMPAGNE);
        assertThat(heard).as("the same tint again is no change").containsExactly("YELLOW");
    }

    /// Each dark tint's body, shade and table head pass their contrast floors on the default ground, [Theme#ATTENTION]
    /// stays treasure's body under each tint, and the tints' labels are fixed in order.
    @Test
    void everyTintReadsOnTheTranscriptsGroundAndAttentionStaysTreasureGold() {
        for (final Tint t : Tint.values()) {
            if (t.light) {
                // a light tint reads on paper, as everyTintReadsOnEveryGround… checks
                continue;
            }
            assertThat(contrast(t.body, Theme.ground())).as(t + "'s body").isGreaterThan(8);
            assertThat(contrast(t.shade, Theme.ground())).as(t + "'s shade").isGreaterThan(4.5);
            assertThat(contrast(t.highlight, t.tableHeadGround())).as(t + "'s table head").isGreaterThan(7);
            Theme.tint(t);
            assertThat(Theme.ATTENTION).as("attention in " + t).isEqualTo(Tint.TREASURE.body);
        }
        assertThat(Tint.values()).extracting(t -> t.label).containsExactly(
                "Treasure gold", "18k yellow gold", "Champagne gold", "Silver", "Tropical forest",
                "Electric blue", "Ochre", "Champagne bronze", "Deep gold", "Navy", "Forest", "Slate ink");
    }

    /// On every ground the transcript's text and a card stand off it and every tint of its mode passes its contrast
    /// floors, [Ground#named] falls back to graphite, and choosing a ground moves [Theme#ground] and the table-head
    /// band and notifies tint listeners.
    @Test
    void everyTintReadsOnEveryGroundAndAGroundChosenWithoutTheLookIsOnlyKept() {
        for (final Ground g : Ground.values()) {
            assertThat(contrast(Theme.fixed(Theme.TRANSCRIPT_TEXT, g.light), g.color)).as("the text on " + g)
                    .isGreaterThan(12);
            assertThat(contrast(((OnGround) Theme.CARD).on(g), g.color)).as("a card stands off " + g)
                    .isGreaterThan(1.2);
            for (final Tint t : Tint.values()) {
                if (t.light != g.light) {
                    continue;
                }
                assertThat(contrast(t.body, g.color)).as(t + "'s body on " + g).isGreaterThan(7.5);
                assertThat(contrast(t.shade, g.color)).as(t + "'s shade on " + g).isGreaterThan(4);
            }
        }
        assertThat(Ground.named("BEIGE")).isEqualTo(Ground.GRAPHITE);
        final List<String> heard = new ArrayList<>();
        final Runnable stop = Theme.onTint(() -> heard.add(Theme.groundChosen().name()));
        Theme.ground(Ground.MIDNIGHT);
        assertThat(Theme.ground()).isEqualTo(Ground.MIDNIGHT.color);
        assertThat(Tint.TREASURE.tableHeadGround()).as("a band mixed over the ground chosen")
                .isEqualTo(Tint.over(Ground.MIDNIGHT.color, Tint.TREASURE.shade, 0.22f));
        Theme.ground(Ground.GRAPHITE);
        stop.run();
        assertThat(heard).as("what listens to the tint hears a ground chosen").containsExactly("MIDNIGHT", "GRAPHITE");
    }

    /** WCAG's contrast ratio of {@code a} over {@code b}. */
    private static double contrast(final Color a, final Color b) {
        final double la = luminance(a);
        final double lb = luminance(b);
        return (Math.max(la, lb) + 0.05) / (Math.min(la, lb) + 0.05);
    }

    private static double luminance(final Color c) {
        return 0.2126 * channel(c.getRed()) + 0.7152 * channel(c.getGreen()) + 0.0722 * channel(c.getBlue());
    }

    private static double channel(final int v) {
        final double s = v / 255.0;
        return s <= 0.03928 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4);
    }
}
