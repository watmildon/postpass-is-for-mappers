// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.task;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;
import org.openstreetmap.josm.plugins.postpass.gui.PostpassPreferences;
import org.openstreetmap.josm.plugins.postpass.task.RefetchLimits.Decision;
import org.openstreetmap.josm.spi.preferences.Config;

/** The refetch limits (PLAN.md D11) as a pure function of counts and preferences. */
class RefetchLimitsTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    @Test
    void emptyAnswer() {
        assertEquals(Decision.EMPTY, RefetchLimits.decide(0, 0, 500, 10_000));
        assertEquals(Decision.EMPTY, RefetchLimits.decide(0, 7, 500, 10_000), "rows without usable ids");
    }

    @Test
    void proceedUpToConfirmThreshold() {
        assertEquals(Decision.PROCEED, RefetchLimits.decide(1, 1, 500, 10_000));
        assertEquals(Decision.PROCEED, RefetchLimits.decide(500, 500, 500, 10_000));
    }

    @Test
    void confirmAboveThreshold() {
        assertEquals(Decision.CONFIRM, RefetchLimits.decide(501, 501, 500, 10_000));
        assertEquals(Decision.CONFIRM, RefetchLimits.decide(10_000, 10_000, 500, 10_000), "exactly the maximum is allowed");
    }

    @Test
    void refuseAboveMax() {
        assertEquals(Decision.REFUSE, RefetchLimits.decide(10_001, 10_001, 500, 10_000), "the LIMIT max+1 row came back");
        assertEquals(Decision.REFUSE, RefetchLimits.decide(9_000, 10_001, 500, 10_000), "rows count, even if some were unusable");
        assertEquals(Decision.REFUSE, RefetchLimits.decide(0, 10_001, 500, 10_000), "refusal wins over empty");
    }

    @Test
    void confirmThresholdAboveMaxNeverConfirms() {
        assertEquals(Decision.PROCEED, RefetchLimits.decide(100, 100, 1_000, 100));
        assertEquals(Decision.REFUSE, RefetchLimits.decide(101, 101, 1_000, 100));
    }

    @Test
    void limitsFromPreferences() {
        try {
            assertEquals(Decision.PROCEED, RefetchLimits.decide(500, 500));
            assertEquals(Decision.CONFIRM, RefetchLimits.decide(501, 501));
            assertEquals(Decision.REFUSE, RefetchLimits.decide(10_001, 10_001));
            Config.getPref().putInt(PostpassPreferences.PREF_CONFIRM_ABOVE, 10);
            Config.getPref().putInt(PostpassPreferences.PREF_MAX, 20);
            assertEquals(Decision.PROCEED, RefetchLimits.decide(10, 10));
            assertEquals(Decision.CONFIRM, RefetchLimits.decide(11, 11));
            assertEquals(Decision.REFUSE, RefetchLimits.decide(21, 21));
        } finally {
            Config.getPref().put(PostpassPreferences.PREF_CONFIRM_ABOVE, null);
            Config.getPref().put(PostpassPreferences.PREF_MAX, null);
        }
    }
}
