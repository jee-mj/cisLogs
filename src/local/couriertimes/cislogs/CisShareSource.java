// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import java.util.regex.Pattern;

/** Company-neutral naming convention for CIS Driver's shared ZIP provider. */
final class CisShareSource {
    private static final Pattern PROVIDER = Pattern.compile(
        "(?:[A-Za-z][A-Za-z0-9_]*\\.)+cisdriver3\\.fileprovider");
    static boolean isProvider(String scheme, String authority) {
        return "content".equals(scheme) && authority != null && PROVIDER.matcher(authority).matches();
    }
    static boolean providerOwnedBy(String authority,String ownerPackage){
        return ownerPackage!=null&&isProvider("content",authority)&&authority.equals(ownerPackage+".fileprovider");
    }
    static boolean approved(String authority,String owner,String fingerprint,String saved){
        return providerOwnedBy(authority,owner)&&fingerprint!=null&&!fingerprint.isEmpty()&&fingerprint.equals(saved);
    }
    static boolean acceptsLocalDocument(String scheme,String authority){
        return "content".equals(scheme)&&("com.android.providers.downloads.documents".equals(authority)
            ||"com.android.externalstorage.documents".equals(authority));
    }
    static boolean accepts(String scheme, String authority, String mime, boolean readGrant) {
        return readGrant && isProvider(scheme, authority) &&
            ("application/zip".equals(mime) || "application/x-zip-compressed".equals(mime));
    }
}
