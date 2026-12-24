// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

final class CalendarMarks {
    static final int PAST=1;
    static final int STORED=2;

    private CalendarMarks() {}

    static int flags(boolean past,boolean stored) {
        return (past ? PAST : 0) | (stored ? STORED : 0);
    }

    static float ringStroke(float span) { return span*.036f; }
    static float lineStroke(float span) { return ringStroke(span)/1.5f; }
    // Radius of the stroke center; compare the visible outer diameters.
    static float selectionRadius(float span) { return span*.48f-ringStroke(span)*.5f; }
    static float permanentRadius(float span) { return span*.48f*.88f*.92f-ringStroke(span)*.5f; }
}
