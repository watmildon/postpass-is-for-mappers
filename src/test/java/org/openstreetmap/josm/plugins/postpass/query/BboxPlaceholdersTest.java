// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Locale;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.Bounds;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;

/**
 * Placeholder expansion. Runs under {@link Locale#GERMANY}, whose decimal comma would turn
 * {@code 8.4} into {@code 8,4} (two SQL arguments) if any number were formatted with the
 * default locale.
 */
class BboxPlaceholdersTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private static Locale saved;

    /** Karlsruhe Marktplatz, unrounded. */
    private static final Bounds MARKT = new Bounds(49.0085, 8.403, 49.01, 8.4055, false);

    @BeforeAll
    static void german() {
        saved = Locale.getDefault();
        Locale.setDefault(Locale.GERMANY);
    }

    @AfterAll
    static void restore() {
        Locale.setDefault(saved);
    }

    @Test
    void runsUnderGermanLocale() {
        assertEquals("8,5", String.format("%.1f", 8.5), "the test really runs with a decimal comma");
    }

    @Test
    void bboxIsTurboStyleEnvelope() {
        assertEquals("geom && ST_SetSRID(ST_MakeBox2D(ST_MakePoint(8.4030000,49.0085000),ST_MakePoint(8.4055000,49.0100000)),4326)",
                BboxPlaceholders.expand("geom && {{bbox}}", MARKT));
    }

    @Test
    void wsenAndLetterCombinations() {
        assertEquals("ST_MakeEnvelope(8.4030000,49.0085000,8.4055000,49.0100000,4326)",
                BboxPlaceholders.expand("ST_MakeEnvelope({{wsen}},4326)", MARKT));
        assertEquals("49.0085000,8.4030000", BboxPlaceholders.expand("{{sw}}", MARKT));
        assertEquals("8.4030000 49.0085000 8.4055000 49.0100000",
                BboxPlaceholders.expand("{{w}} {{s}} {{e}} {{n}}", MARKT));
        assertEquals("49.0100000,8.4055000,49.0085000,8.4030000", BboxPlaceholders.expand("{{nesw}}", MARKT));
        assertEquals("8.4030000,8.4030000", BboxPlaceholders.expand("{{ww}}", MARKT));
    }

    @Test
    void everyPlaceholderIsReplaced() {
        String out = BboxPlaceholders.expand("a {{bbox}} b {{wsen}} c {{bbox}}", MARKT);
        assertFalse(out.contains("{{"), out);
        assertEquals(2, out.split("ST_SetSRID", -1).length - 1, out);
    }

    @Test
    void roundsToSevenDecimals() {
        Bounds b = new Bounds(-33.123456789, 151.000000049, -33.00000006, 151.99999999, false);
        assertEquals("151.0000000,-33.1234568,152.0000000,-33.0000001", BboxPlaceholders.expand("{{wsen}}", b));
        assertEquals("0.0000000", BboxPlaceholders.coord(0, 180));
        assertEquals("-12.5000000", BboxPlaceholders.coord(-12.5, 180));
    }

    @Test
    void clampsToValidRange() {
        Bounds b = new Bounds(-91.5, -180.0000001, 95, 200, false);
        assertEquals("-180.0000000,-90.0000000,180.0000000,90.0000000", BboxPlaceholders.expand("{{wsen}}", b));
    }

    @Test
    void refusesAreaAcrossAntimeridian() {
        Bounds fiji = new Bounds(-20, 177, -15, -178, false);
        assertTrue(fiji.crosses180thMeridian());
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> BboxPlaceholders.expand("geom && {{bbox}}", fiji));
        assertTrue(e.getMessage().contains("180th meridian"), e.getMessage());
    }

    @Test
    void unknownPlaceholderIsAnError() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> BboxPlaceholders.expand("geom && {{bbox}} AND {{center}}", MARKT));
        assertEquals("Unknown placeholder {{center}}", e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> BboxPlaceholders.expand("{{wsenw}}", MARKT), "five letters");
        assertThrows(IllegalArgumentException.class, () -> BboxPlaceholders.expand("{{BBOX}}", MARKT));
        assertThrows(IllegalArgumentException.class, () -> BboxPlaceholders.expand("{{}}", MARKT));
        assertThrows(IllegalArgumentException.class, () -> BboxPlaceholders.expand("{{ bbox }}", MARKT));
    }

    @Test
    void queryWithoutPlaceholdersIsUnchanged() {
        String q = "SELECT osm_type, osm_id FROM postpass_point WHERE tags @> '{\"amenity\":\"bench\"}' AND geom && ST_MakeEnvelope(1.5,2,3,4,4326)";
        assertSame(q, BboxPlaceholders.expand(q, MARKT));
        assertSame(q, BboxPlaceholders.expand(q, null), "no area needed without placeholders");
    }

    @Test
    void placeholderWithoutBoundsIsRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> BboxPlaceholders.expand("geom && {{bbox}}", null));
        assertEquals("Select a download area first.", e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> BboxPlaceholders.expand("{{n}}", null));
    }

    @Test
    void replacementTextIsLiteral() {
        // Matcher.appendReplacement would read '$' and '\' in a replacement as group references.
        String q = "SELECT '$1 \\\\' AS x, {{w}}";
        assertEquals("SELECT '$1 \\\\' AS x, 8.4030000", BboxPlaceholders.expand(q, MARKT));
    }
}
