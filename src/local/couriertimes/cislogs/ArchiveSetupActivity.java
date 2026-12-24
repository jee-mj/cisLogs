// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.*;
import android.net.Uri;
import android.os.Bundle;
import android.view.WindowManager;
import android.widget.*;
import java.io.*;
import java.util.Arrays;

/** One deliberate setup/recovery screen. The recovery secret exists only in memory. */
public final class ArchiveSetupActivity extends Activity {
    private static final int PICK_KEY=701;
    private LinearLayout body;
    private byte[] keyFile;
    private boolean busy;
    private boolean enrollment;
    private interface Task<T>{T run()throws Exception;}
    private interface Done<T>{void accept(T value);}
    @Override public void onCreate(Bundle state){
        super.onCreate(state);
        enrollment=getIntent().getBooleanExtra("enroll",false);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        ScrollView scroll=new ScrollView(this);body=new LinearLayout(this);body.setOrientation(LinearLayout.VERTICAL);
        int pad=(int)(24*getResources().getDisplayMetrics().density);body.setPadding(pad,pad,pad,pad);scroll.addView(body);setContentView(scroll);
        render();
    }
    private void title(String text){TextView view=new TextView(this);view.setText(text);view.setTextSize(24);body.addView(view);}
    private void paragraph(String text){TextView view=new TextView(this);view.setText(text);view.setTextSize(16);body.addView(view);}
    private void button(String text,Runnable action){Button b=new Button(this);b.setText(text);b.setEnabled(!busy);b.setOnClickListener(v->action.run());body.addView(b);}
    private void render(){
        body.removeAllViews();title(enrollment?"Android archive backup":"Protected archive");
        if(busy){paragraph("Verifying protected archive. Please wait.");return;}
        if(enrollment){
            AndroidVaultManager.BackupState state=AndroidVaultManager.backupState(this);
            switch(state){
                case ENABLED:
                    paragraph("Recovery file verified. Android can back up the encrypted archive when the backup transport permits it.");break;
                case VERIFIED_PENDING:
                    paragraph("Your recovery file was verified and the local archive remains usable. Retry enabling Android backup.");
                    button("Retry Android backup",()->run(()->{AndroidVaultManager.retryVerifiedEnrollment(this);return true;},ok->done(),"Backup could not be enabled. Local logs are still protected."));break;
                case DISABLED:
                    paragraph("Your archive is already encrypted on this phone. Optional Android backup can copy the encrypted archive through your configured backup transport. To recover it on another phone, create and save a separate recovery key file. Enable backup only if authorised.");
                    button("Create recovery key file",this::generate);break;
                case PENDING:
                    if(keyFile!=null){
                        paragraph("Email the recovery key file to an address you control. After sending, save the attachment and verify that saved file below.");
                        button("Compose recovery email",this::compose);
                    }else{
                        paragraph("Backup enrollment is unfinished. Your local archive remains usable. Verify a previously saved file or create a new one.");
                        button("Create replacement key file",()->new AlertDialog.Builder(this).setTitle("Replace unconfirmed key file?").setMessage("Any earlier unconfirmed recovery file will no longer work.").setNegativeButton("Cancel",null).setPositiveButton("Replace",(d,w)->generate()).show());
                    }
                    button("Verify saved key file",this::pick);break;
            }
        }else{
            if(AndroidVaultManager.state(this)==AndroidVaultManager.State.RESTORE){
                paragraph("An encrypted Android backup was restored to this phone. Select the recovery key file you saved to recover its contents.");
                button("Select recovery key file",this::pick);
            }else{
                paragraph("The encrypted archive could not be opened. The archive may use an unsupported format. No keys or existing data were reset.");
                button("Retry opening archive",()->run(()->AndroidVaultManager.open(this),ignored->done(),"The protected archive cannot be opened. No files were reset."));
            }
        }
        button("Close",this::finish);
    }
    private void generate(){run(()->AndroidVaultManager.createOrReissue(this),file->{wipe();keyFile=file;render();},"The recovery file could not be created. No archive was reset.");}
    private void compose(){
        if(keyFile==null)return;
        try{RecoveryEmail.compose(this,keyFile);render();}
        catch(ActivityNotFoundException e){notice("No email app that supports attachments was found. Setup is not confirmed.");}
        catch(RuntimeException e){notice("Could not open an email draft. Setup is not confirmed.");}
    }
    private void pick(){try{startActivityForResult(RecoveryEmail.chooseRecoveryFile(),PICK_KEY);}catch(ActivityNotFoundException e){notice("No file picker is available.");}}
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request!=PICK_KEY||result!=RESULT_OK||data==null)return;
        Uri uri=data.getData();if(uri==null||!"content".equals(uri.getScheme())||"local.couriertimes.cislogs.recovery".equals(uri.getAuthority())){notice("Choose a recovery key file.");return;}
        run(()->{try(InputStream in=getContentResolver().openInputStream(uri)){if(in==null)throw new IOException("File unavailable");AndroidVaultManager.useRecoveryFile(this,in);return true;}},ok->{wipe();RecoveryAttachmentProvider.revoke(this);if(enrollment)done();else run(()->AndroidVaultManager.open(this),ignored->done(),"The recovered archive could not be opened. No files were reset.");},"The recovery file or encrypted archive could not be verified. No files were reset.");
    }
    private void done(){setResult(RESULT_OK);finish();}
    private <T> void run(Task<T> task,Done<T> done,String failure){
        if(busy)return;busy=true;render();
        Thread worker=new Thread(()->{
            try{T value=task.run();runOnUiThread(()->{
                if(isDestroyed()||isFinishing()){if(value instanceof byte[])Arrays.fill((byte[])value,(byte)0);return;}
                busy=false;render();done.accept(value);
            });}catch(Exception e){runOnUiThread(()->{if(isDestroyed()||isFinishing())return;busy=false;render();notice(failure);});}
        },"archive-setup");worker.start();
    }
    private void notice(String message){Toast.makeText(this,message,Toast.LENGTH_LONG).show();}
    private void wipe(){if(keyFile!=null)Arrays.fill(keyFile,(byte)0);keyFile=null;}
    @Override protected void onDestroy(){wipe();super.onDestroy();}
}
