// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import java.time.YearMonth;

final class MonthGrid {
    private MonthGrid() {}

    static int firstColumn(YearMonth month) {
        return month.atDay(1).getDayOfWeek().getValue()-1;
    }

    static int weekCount(YearMonth month) {
        return (firstColumn(month)+month.lengthOfMonth()+6)/7;
    }
}
