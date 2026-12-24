# cisLogs

cisLogs is an independent Android utility for couriers using CIS Driver 3 to keep their own authorised work records, review shift times and verify payment. It is not an official payroll system and is not affiliated with or endorsed by CIS Driver. Recorded hours do not establish payable entitlement. The app has no network permission or telemetry.

## Install

1. Open [GitHub Releases](https://github.com/jee-mj/cisLogs/releases) and download the signed `.apk` from the release you want. Android 8 or newer is required. This is direct distribution, not a Google Play installation. The `.idsig` file is for supported incremental developer installation and is not needed for ordinary APK installation.
2. Check the APK's SHA-256 against the checksum supplied on that release. On a computer with `sha256sum`, run `sha256sum <downloaded-apk>` and compare the full result; on macOS use `shasum -a 256 <downloaded-apk>`. If the checksum differs, do not install it.
3. Open the APK on Android and follow the installation prompt. If Android asks to allow installation from your browser or file manager, grant permission only for the installation and revoke it afterwards. Keep a separate copy of your records before replacing any differently signed installation.

## Use

1. In CIS Driver, open **System Info**, choose **Email System Logs**, then share the ZIP to cisLogs. Alternatively, save the ZIP to on-device Downloads, select the intended work date in cisLogs Calendar and tap **Store logs**.
2. Select the work date. Open the stored backup, review the recorded times and edit any incorrect information. Enter the odometer reading when prompted. The Original report reflects retained source evidence; corrections appear in the current report. Unknown times are not inferred.
3. Use Calendar **Share** to send the selected report through Android’s share chooser. Review the contents and recipient before sending. Standard ZIP downloads use stricter privacy filtering.
4. To mark a date, long-press the date or its date heading and choose **Mark** or **Unmark**.
5. Archives are encrypted automatically. To enable recoverable encrypted Android backup, open **Settings → Enable Android backup**, generate a recovery file, save it separately (for example by emailing it to yourself using your chosen email app), and verify the saved attachment. Backup completion is not guaranteed by the app.
6. For intentional diagnostic or portable archive transfer, long-press the cisLogs launcher icon and choose **Launch Debug Mode**. Debug exports are plaintext and can retain additional diagnostic data and permitted annotations. Keep them private and only import authorised archives. Standard exports and Debug exports serve different purposes.

See [Privacy and data handling](PRIVACY.md), [Build from source](BUILD.md), [Third-party source references](THIRD_PARTY_SOURCES.md) and [Security reporting](SECURITY.md). Never post production logs, customer or driver details, or recovery keys in public issues.

## Licence

Copyright © 2026 jee-mj. GNU General Public License, version 3 only. See [LICENSE](LICENSE). Third-party libraries retain their respective [licences and notices](third-party-notices/). Intended use does not impose additional restrictions on the software licence.
