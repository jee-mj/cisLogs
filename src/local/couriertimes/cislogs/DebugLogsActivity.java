// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

/** Explicit launcher-shortcut entry. There is no persisted flag or external intent extra. */
public final class DebugLogsActivity extends LogsActivity {
    @Override protected boolean diagnosticsEnabled() { return true; }
}
