package com.solarized.firedown.ui.adapters;

import com.solarized.firedown.utils.Utils;

/**
 * The facts a FINISHED download's tile (grid) or third line (list) states:
 * "3:40 · 25 MB", "3:40 · 25 MB · 22 dic". Pure text, so every sort, filter
 * and type is checked in {@code DownloadFactsTest}.
 *
 * <p>What a header or a chip states is not repeated, per sort and filter and
 * never per row, so one list drops the same field everywhere. The size is
 * stated by the size sort's headers alone; a filter chip states the type.
 */
final class DownloadFacts {

    static final String SEPARATOR = " · ";

    private DownloadFacts() {
    }

    /**
     * The grid tile's facts after its type label.
     *
     * @param secondary  duration, resolution or language; may be missing
     * @param sizeSorted the section headers state the size bucket
     * @param typeHidden a filter chip hides the type label; the size then stays
     *                   whatever the sort, for a document, an APK or an archive
     *                   has nothing else to state
     * @return "" when there is nothing to state
     */
    static String grid(String secondary, long size, boolean sizeSorted, boolean typeHidden) {
        return join(secondary, sizeSorted && !typeHidden ? null : sizeText(size), null);
    }

    /**
     * The line as a right-to-left screen reads it. Facts are mostly digits and
     * Latin letters ("1080p"), so such a line was laid out left to right: its
     * first separator stood at the far end and the last fact touched the type
     * label. Here the line runs right to left and each fact keeps its own
     * direction ("45 MB" stays "45 MB").
     */
    static String inReadingOrder(String line, boolean rightToLeft) {
        if (!rightToLeft || line.isEmpty()) return line;
        boolean first = !line.startsWith(SEPARATOR);
        String facts = first ? line : line.substring(SEPARATOR.length());
        return '\u200F' + (first ? "" : SEPARATOR)
                + '\u2068' + facts.replace(SEPARATOR, '\u2069' + SEPARATOR + '\u2068') + '\u2069';
    }

    /**
     * The list row's third line: the identifying fact first, housekeeping
     * after. A null {@code date} is one the header already states.
     */
    static String list(String secondary, long size, boolean sizeSorted, String date) {
        return join(secondary, sizeSorted ? null : sizeText(size), date);
    }

    /** Null when unknown: a live or chunked source can finish with none. */
    private static String sizeText(long size) {
        return size > 0 ? Utils.getFileSize(size) : null;
    }

    private static String join(String... facts) {
        StringBuilder out = new StringBuilder();
        for (String fact : facts) {
            if (fact == null || fact.isEmpty()) continue;
            if (out.length() > 0) out.append(SEPARATOR);
            out.append(fact);
        }
        return out.toString();
    }
}
