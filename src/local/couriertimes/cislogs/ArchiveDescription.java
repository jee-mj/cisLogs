// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import java.util.regex.Pattern;

final class ArchiveDescription {
    private static final Pattern LEADING_TAGS=Pattern.compile("^(?:\\s*\\[[^\\[\\]\\r\\n]*\\])+\\s*");

    private ArchiveDescription() {}

    static String withoutLeadingTags(String description) {
        return LEADING_TAGS.matcher(description).replaceFirst("");
    }
}
