// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import java.security.MessageDigest;
import java.util.*;

/** An explicit, device-local approval binds the actual provider owner and current signing set. */
final class AndroidShareTrust {
    static final class Identity {
        final String packageName,label,fingerprint;
        Identity(String packageName,String label,String fingerprint){
            this.packageName=packageName;this.label=label;this.fingerprint=fingerprint;
        }
    }
    private AndroidShareTrust(){}
    static Identity resolve(Context context,Uri uri){
        PackageManager pm=context.getPackageManager();
        try {
            ProviderInfo provider=pm.resolveContentProvider(uri.getAuthority(),0);
            if(provider==null)return new Identity("Unknown application","Unknown application",null);
            String pkg=provider.packageName;
            String label=provider.applicationInfo.loadLabel(pm).toString().replaceAll("\\p{C}","");
            if(label.length()>80)label=label.substring(0,80);
            // A compatible authority name is not evidence of identity. Require the actual
            // provider owner to match it before allowing a persistent trust decision.
            if(!CisShareSource.providerOwnedBy(uri.getAuthority(),pkg))return new Identity(pkg,label,null);
            @SuppressWarnings("deprecation")
            PackageInfo info=pm.getPackageInfo(pkg,Build.VERSION.SDK_INT>=28?PackageManager.GET_SIGNING_CERTIFICATES:PackageManager.GET_SIGNATURES);
            @SuppressWarnings("deprecation")
            Signature[] signatures=Build.VERSION.SDK_INT>=28&&info.signingInfo!=null?info.signingInfo.getApkContentsSigners():info.signatures;
            if(signatures==null||signatures.length==0)return new Identity(pkg,label,null);
            List<String> digests=new ArrayList<>();
            MessageDigest digest=MessageDigest.getInstance("SHA-256");
            for(Signature signature:signatures){
                StringBuilder hex=new StringBuilder();
                for(byte b:digest.digest(signature.toByteArray()))hex.append(String.format(Locale.ROOT,"%02x",b&255));
                digests.add(hex.toString());
            }
            Collections.sort(digests);
            return new Identity(pkg,label,android.text.TextUtils.join(",",digests));
        }catch(Exception unavailable){return new Identity("Unknown application","Unknown application",null);}
    }
    private static SharedPreferences choices(Context c){return c.getSharedPreferences("trusted_share_sources",Context.MODE_PRIVATE);}
    static boolean isApproved(Context c,Identity id,Uri uri){
        return CisShareSource.approved(uri.getAuthority(),id.packageName,id.fingerprint,choices(c).getString(id.packageName,null));
    }
    static boolean stillMatches(Context c,Identity before,Uri uri){
        Identity after=resolve(c,uri);
        return before.packageName.equals(after.packageName)&&Objects.equals(before.fingerprint,after.fingerprint);
    }
    static boolean approve(Context c,Identity before,Uri uri){
        Identity after=resolve(c,uri);
        if(before.fingerprint==null||!before.packageName.equals(after.packageName)||!before.fingerprint.equals(after.fingerprint))return false;
        return choices(c).edit().putString(after.packageName,after.fingerprint).commit();
    }
}
