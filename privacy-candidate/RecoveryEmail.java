// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import android.app.Activity;
import android.content.*;
import android.content.pm.*;
import android.net.Uri;
import java.util.*;

/** Draft only: recipient is chosen by the user in the email application, never sent by cisLogs. */
final class RecoveryEmail {
    static void compose(Activity activity,byte[] keyFile)throws ActivityNotFoundException {
        PackageManager manager=activity.getPackageManager();
        List<ResolveInfo> mail=manager.queryIntentActivities(new Intent(Intent.ACTION_SENDTO,Uri.parse("mailto:")),0);
        Set<String> packages=new LinkedHashSet<>();
        for(ResolveInfo info:mail)if(info.activityInfo!=null)packages.add(info.activityInfo.packageName);
        List<Intent> drafts=new ArrayList<>();
        for(String pkg:packages){
            Intent draft=new Intent(Intent.ACTION_SEND).setType("application/octet-stream").setPackage(pkg);
            if(draft.resolveActivity(manager)!=null)drafts.add(draft);
        }
        if(drafts.isEmpty())throw new ActivityNotFoundException("No attachment-capable email application");
        Uri file=RecoveryAttachmentProvider.issue(activity,keyFile);
        ClipData clip=ClipData.newRawUri(RecoveryEnvelope.ATTACHMENT_FILENAME,file);
        for(Intent draft:drafts){
            draft.putExtra(Intent.EXTRA_SUBJECT,"cisLogs recovery key");
            draft.putExtra(Intent.EXTRA_TEXT,"Keep this recovery key file safe. Anyone with it and your encrypted backup can recover the archive.");
            draft.putExtra(Intent.EXTRA_STREAM,file);draft.setClipData(clip);draft.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        Intent chooser=Intent.createChooser(drafts.remove(0),"Compose recovery email");
        if(!drafts.isEmpty())chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS,drafts.toArray(new Intent[0]));
        chooser.setClipData(clip);chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try{activity.startActivity(chooser);}catch(ActivityNotFoundException failure){RecoveryAttachmentProvider.revoke(activity);throw failure;}
    }
    // Restore picker is user initiated. The selected content stream still has to pass exact
    // format, vault identity and authenticated recovery wrap verification before any restore.
    static Intent chooseRecoveryFile(){
        return new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*");
    }
}
