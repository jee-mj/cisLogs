// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import android.content.*;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.*;
import android.provider.OpenableColumns;
import java.io.*;
import java.security.SecureRandom;
import java.util.*;

/** Short-lived read-only recovery attachment provider; secret bytes are never persisted. */
public final class RecoveryAttachmentProvider extends ContentProvider {
    private static final String AUTHORITY="local.couriertimes.cislogs.recovery";
    private static final String NAME=RecoveryEnvelope.ATTACHMENT_FILENAME;
    private static final long TTL=15*60*1000;
    private static final Object LOCK=new Object();
    private static final Handler MAIN=new Handler(Looper.getMainLooper());
    private static final SecureRandom RNG=new SecureRandom();
    private static byte[] secret;
    private static Uri current;
    private static long expiry;

    static Uri issue(Context context,byte[] recoveryFile){
        if(recoveryFile.length!=RecoveryEnvelope.FILE_LENGTH)throw new IllegalArgumentException("Invalid recovery attachment");
        synchronized(LOCK){
            clearLocked(context);
            byte[] token=new byte[24];RNG.nextBytes(token);
            String id=android.util.Base64.encodeToString(token,android.util.Base64.URL_SAFE|android.util.Base64.NO_WRAP|android.util.Base64.NO_PADDING);
            Uri uri=Uri.parse("content://"+AUTHORITY+"/").buildUpon().appendPath(id).appendPath(NAME).build();
            secret=recoveryFile.clone();current=uri;expiry=SystemClock.elapsedRealtime()+TTL;
            Context app=context.getApplicationContext();
            MAIN.postDelayed(()->{synchronized(LOCK){if(uri.equals(current))clearLocked(app);}},TTL);
            return uri;
        }
    }
    static void revoke(Context context){synchronized(LOCK){clearLocked(context);}}
    private static void clearLocked(Context context){
        if(secret!=null)Arrays.fill(secret,(byte)0);
        if(current!=null)context.revokeUriPermission(current,Intent.FLAG_GRANT_READ_URI_PERMISSION);
        secret=null;current=null;expiry=0;
    }
    private byte[] authorised(Uri uri)throws FileNotFoundException {
        Context context=getContext();
        if(context==null||context.checkCallingOrSelfUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION)!=android.content.pm.PackageManager.PERMISSION_GRANTED)
            throw new FileNotFoundException("Recovery attachment unavailable");
        synchronized(LOCK){
            if(secret==null||!uri.equals(current)||SystemClock.elapsedRealtime()>expiry)
                throw new FileNotFoundException("Recovery attachment unavailable");
            return secret.clone();
        }
    }
    @Override public boolean onCreate(){return true;}
    @Override public String getType(Uri uri){return "application/octet-stream";}
    @Override public Cursor query(Uri uri,String[] projection,String selection,String[] selectionArgs,String sortOrder){
        byte[] value;
        try{value=authorised(uri);}catch(FileNotFoundException e){return null;}
        try {
            String[] cols=projection==null?new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE}:projection;
            MatrixCursor cursor=new MatrixCursor(cols);Object[] row=new Object[cols.length];
            for(int i=0;i<cols.length;i++){if(OpenableColumns.DISPLAY_NAME.equals(cols[i]))row[i]=NAME;else if(OpenableColumns.SIZE.equals(cols[i]))row[i]=value.length;}
            cursor.addRow(row);return cursor;
        }finally{Arrays.fill(value,(byte)0);}
    }
    @Override public ParcelFileDescriptor openFile(Uri uri,String mode)throws FileNotFoundException{
        if(!"r".equals(mode))throw new FileNotFoundException("Read-only recovery attachment");
        byte[] bytes=authorised(uri);
        try{
            ParcelFileDescriptor[] pipe=ParcelFileDescriptor.createPipe();
            Thread writer=new Thread(()->{
                try(OutputStream out=new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])){out.write(bytes);}
                catch(IOException ignored){}finally{Arrays.fill(bytes,(byte)0);}
            },"recovery-attachment");
            writer.setDaemon(true);writer.start();return pipe[0];
        }catch(IOException e){Arrays.fill(bytes,(byte)0);throw new FileNotFoundException("Recovery attachment unavailable");}
    }
    @Override public Uri insert(Uri u,ContentValues v){throw new UnsupportedOperationException();}
    @Override public int delete(Uri u,String s,String[] a){throw new UnsupportedOperationException();}
    @Override public int update(Uri u,ContentValues v,String s,String[] a){throw new UnsupportedOperationException();}
}
