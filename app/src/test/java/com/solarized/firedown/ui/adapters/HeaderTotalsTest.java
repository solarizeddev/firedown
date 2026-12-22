package com.solarized.firedown.ui.adapters;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.solarized.firedown.utils.GroupAggregate;

import org.junit.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Section header numbers across list generations. */
public class HeaderTotalsTest {

    private static final int TODAY = 1, WEEK = 2, BIG = 100, SMALL = 104;

    private static Map<Integer, GroupAggregate> totals(int... categoryCountSize) {
        Map<Integer, GroupAggregate> out = new HashMap<>();
        for (int i = 0; i < categoryCountSize.length; i += 3) {
            out.put(categoryCountSize[i], new GroupAggregate(categoryCountSize[i + 1], categoryCountSize[i + 2]));
        }
        return out;
    }

    @Test
    public void aSortChange_keepsTheOldHeadersNumbersUntilTheyLeave() {
        HeaderTotals t = new HeaderTotals();
        t.update(totals(TODAY, 3, 300, WEEK, 1, 50));
        // Only the new headers are to be rebound; the old ones read the same.
        assertEquals(Set.of(BIG, SMALL), t.update(totals(BIG, 2, 340, SMALL, 2, 10)));
        assertEquals(new GroupAggregate(3, 300), t.get(TODAY));
        assertEquals(new GroupAggregate(2, 340), t.get(BIG));
        // A second generation of the new sort before the list landed.
        t.update(totals(BIG, 3, 400));
        assertEquals(new GroupAggregate(3, 300), t.get(TODAY));
        assertEquals(new GroupAggregate(3, 400), t.get(BIG));
    }

    @Test
    public void theNewestNumbersWin_alsoForACategoryThatComesBack() {
        HeaderTotals t = new HeaderTotals();
        t.update(totals(TODAY, 3, 300));
        t.update(totals(BIG, 3, 300));
        assertEquals(Set.of(TODAY), t.update(totals(TODAY, 2, 200)));
        assertEquals(new GroupAggregate(2, 200), t.get(TODAY));
        assertEquals(Set.of(TODAY), t.update(totals(TODAY, 1, 100)));
        assertEquals(new GroupAggregate(1, 100), t.get(TODAY));
    }

    @Test
    public void unchangedNumbers_rebindNothing() {
        HeaderTotals t = new HeaderTotals();
        assertNull(t.get(TODAY));
        t.update(totals(TODAY, 3, 300, WEEK, 1, 50));
        assertTrue(t.update(totals(TODAY, 3, 300, WEEK, 1, 50)).isEmpty());
        assertEquals(Set.of(WEEK), t.update(totals(TODAY, 3, 300, WEEK, 2, 60)));
    }
}
