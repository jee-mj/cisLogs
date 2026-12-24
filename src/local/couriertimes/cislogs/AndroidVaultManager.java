// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.security.keystore.StrongBoxUnavailableException;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import javax.crypto.SecretKey;

/** Application entry point for verified encrypted storage; never falls back to cleartext. */
final class AndroidVaultManager {
    enum State { NEW, MIGRATION_REQUIRED, RESTORE, READY, BLOCKED }
    enum BackupState { DISABLED, PENDING, VERIFIED_PENDING, ENABLED }
    private static final Object LOCK=new Object();
    private static LogArchive opened;
    private static ProtectedArchiveBackend activeBackend;
    private AndroidVaultManager(){}
    private static Path portable(Context c){return c.getFilesDir().toPath().resolve("protected-archive-v2");}
    private static Path runtime(Context c){return c.getNoBackupFilesDir().toPath().resolve("protected-archive-runtime-v2");}
    private static Path local(Context c){return c.getNoBackupFilesDir().toPath().resolve("protected-archive-local");}
    private static Path stateDir(Context c){return c.getNoBackupFilesDir().toPath().resolve("protected-archive-state");}
    private static Path legacy(Context c){return c.getNoBackupFilesDir().toPath().resolve("cis-logs-v5");}
    private static boolean unsupportedOldVault(Context c){
        return Files.exists(c.getFilesDir().toPath().resolve("protected-archive"),LinkOption.NOFOLLOW_LINKS)
            ||Files.exists(c.getNoBackupFilesDir().toPath().resolve("protected-archive-runtime"),LinkOption.NOFOLLOW_LINKS)
            ||Files.exists(legacy(c),LinkOption.NOFOLLOW_LINKS)
            ||Files.exists(c.getNoBackupFilesDir().toPath().resolve("protected-archive-policy-quarantine"),LinkOption.NOFOLLOW_LINKS);
    }
    private static void verifyOrQuarantine(Context c,ProtectedLogRepository repo)throws IOException,GeneralSecurityException{
        try{repo.verifyPrivacyPolicy();}
        catch(ProtectedLogRepository.PrivacyPolicyException older){
            // Preserve encrypted bytes and key material. Remove unsupported records from
            // the backup allowlist; never replace or silently migrate their contents.
            if(Files.exists(portable(c),LinkOption.NOFOLLOW_LINKS)){
                Path target=c.getNoBackupFilesDir().toPath().resolve("protected-archive-policy-quarantine");
                if(!Files.exists(target,LinkOption.NOFOLLOW_LINKS))Files.move(portable(c),target,StandardCopyOption.ATOMIC_MOVE);
            }
            throw older;
        }
    }
    private static PortableVault vault(Context c){
        return Files.exists(portable(c),LinkOption.NOFOLLOW_LINKS)
            ?new PortableVault(portable(c),local(c))
            :new PortableVault(runtime(c),local(c),true);
    }
    static BackupState backupState(Context c){synchronized(LOCK){
        if(marker(c,"confirmed")&&Files.exists(portable(c),LinkOption.NOFOLLOW_LINKS))return BackupState.ENABLED;
        if(marker(c,"confirmed")&&Files.exists(runtime(c),LinkOption.NOFOLLOW_LINKS))return BackupState.VERIFIED_PENDING;
        return Files.isRegularFile(runtime(c).resolve("portable.wrap"),LinkOption.NOFOLLOW_LINKS)?BackupState.PENDING:BackupState.DISABLED;
    }}
    private static boolean marker(Context c,String name){return Files.isRegularFile(stateDir(c).resolve(name),LinkOption.NOFOLLOW_LINKS);}
    private static void mark(Context c,String name)throws IOException{
        Path dir=stateDir(c);Files.createDirectories(dir);Path target=dir.resolve(name);
        if(Files.exists(target,LinkOption.NOFOLLOW_LINKS)){if(!Files.isRegularFile(target,LinkOption.NOFOLLOW_LINKS))throw new IOException("Invalid archive state");return;}
        Path tmp=Files.createTempFile(dir,"state-",".part");try{
            try(FileOutputStream out=new FileOutputStream(tmp.toFile())){out.write(1);out.getFD().sync();}
            Files.move(tmp,target,StandardCopyOption.ATOMIC_MOVE);
        }finally{Files.deleteIfExists(tmp);}
    }
    static State state(Context c){synchronized(LOCK){
        if(unsupportedOldVault(c))return State.BLOCKED;
        boolean p=Files.exists(portable(c),LinkOption.NOFOLLOW_LINKS),r=Files.exists(runtime(c),LinkOption.NOFOLLOW_LINKS);
        boolean device=Files.isRegularFile(local(c).resolve("device.wrap"),LinkOption.NOFOLLOW_LINKS);
        boolean ready=marker(c,"ready"),confirmed=marker(c,"confirmed");
        if(p&&r)return State.BLOCKED;
        if(p&&!device){
            if(!ready&&!confirmed&&!marker(c,"initializing")&&freshRestoreSlot(c))return State.RESTORE;
            if(!ready&&!confirmed&&marker(c,"initializing")&&!PortableVault.catalogExists(portable(c)))return State.NEW;
            return State.BLOCKED;
        }
        Path source=p?portable(c):runtime(c);
        if(!PortableVault.catalogExists(source)){
            if(!ready&&!confirmed&&(marker(c,"initializing")||marker(c,"device-initializing")||(!p&&!r&&!device)))return State.NEW;
            return State.BLOCKED;
        }
        if(!device)return State.BLOCKED;
        return ready?State.READY:State.MIGRATION_REQUIRED;
    }}
    private static boolean freshRestoreSlot(Context c){
        Path dir=local(c);
        if(!Files.exists(dir,LinkOption.NOFOLLOW_LINKS))return true;
        if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS))return false;
        try(DirectoryStream<Path> contents=Files.newDirectoryStream(dir)){
            for(Path p:contents){
                // A failed atomic device-wrap installation may leave only a ciphertext temp.
                if(!p.getFileName().toString().matches("key-wrap-[0-9]+\\.part")||!Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS))return false;
            }
            return true;
        }catch(IOException e){return false;}
    }
    /** Prefer StrongBox, then the Android Keystore (TEE/software according to the device). */
    private static SecretKey prepareKey(Context c)throws IOException,GeneralSecurityException{
        if(AndroidArchiveKey.exists())return AndroidArchiveKey.requireExisting();
        if(Files.exists(local(c).resolve("device.wrap"),LinkOption.NOFOLLOW_LINKS))throw new GeneralSecurityException("Existing device key missing");
        boolean strongbox=Build.VERSION.SDK_INT>=28&&c.getPackageManager().hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE);
        if(strongbox){
            try{return AndroidArchiveKey.createForEmptyArchive(true,false);}
            catch(StrongBoxUnavailableException unavailable){
                if(AndroidArchiveKey.exists())return AndroidArchiveKey.requireExisting();
            }
        }
        return AndroidArchiveKey.createForEmptyArchive(false,false);
    }
    private static SecretKey key(Context c)throws IOException,GeneralSecurityException{return AndroidArchiveKey.requireExisting();}
    private static ProtectedLogRepository repository(Context c,SecretKey key)throws IOException,GeneralSecurityException{
        PortableVault vault=vault(c);return new ProtectedLogRepository(vault.open(key),vault.stage(key));
    }
    /** Only after verified recovery attachment, under the active backend's archive lock. */
    private static ProtectedLogRepository promote(Context c,SecretKey key)throws IOException,GeneralSecurityException{
        if(!marker(c,"confirmed")||!Files.isRegularFile(runtime(c).resolve("portable.wrap"),LinkOption.NOFOLLOW_LINKS)
                ||Files.exists(portable(c),LinkOption.NOFOLLOW_LINKS))throw new IOException("Archive backup promotion unavailable");
        PortableVault localVault=new PortableVault(runtime(c),local(c),true);
        localVault.open(key).verifyAll();
        new ProtectedLogRepository(localVault.open(key),localVault.stage(key)).verifyPrivacyPolicy();
        ProtectedLogRepository destination=localVault.prepareRelocation(key,portable(c));
        Files.move(runtime(c),portable(c),StandardCopyOption.ATOMIC_MOVE);
        return destination;
    }
    /** Prepare or replace only a pending, off-backup-root recovery wrap; normal use remains available. */
    static byte[] createOrReissue(Context c)throws IOException {synchronized(LOCK){
        try{
            if(state(c)!=State.READY||backupState(c)==BackupState.ENABLED||marker(c,"confirmed"))throw new IOException("Recovery enrollment unavailable");
            SecretKey key=key(c);
            return activeBackend==null?vault(c).prepareRecovery(key):activeBackend.exclusive(()->vault(c).prepareRecovery(key));
        }catch(GeneralSecurityException|RuntimeException e){throw new IOException("Could not create recovery key",e);}
    }}
    /** Verify saved external attachment; promote atomically only after confirmation. */
    static void useRecoveryFile(Context c,InputStream file)throws IOException {synchronized(LOCK){
        try{
            State s=state(c);
            if(s==State.RESTORE){
                SecretKey key=prepareKey(c);mark(c,"restoring");
                vault(c).restore(key,file);verifyOrQuarantine(c,repository(c,key));mark(c,"confirmed");return;
            }
            if(s!=State.READY||(backupState(c)!=BackupState.PENDING&&backupState(c)!=BackupState.VERIFIED_PENDING))throw new IOException("Recovery enrollment unavailable");
            SecretKey key=key(c);
            if(activeBackend==null){
                vault(c).verifyRecoveryFile(key,file);mark(c,"confirmed");promote(c,key);
            }else activeBackend.relocate(()->{
                vault(c).verifyRecoveryFile(key,file);mark(c,"confirmed");return promote(c,key);
            });
        }catch(GeneralSecurityException|RuntimeException e){throw new IOException("Recovery file or archive could not be authenticated",e);}
    }}
    static void retryVerifiedEnrollment(Context c)throws IOException{synchronized(LOCK){
        try{
            if(backupState(c)!=BackupState.VERIFIED_PENDING)throw new IOException("No pending backup enrollment");
            SecretKey key=key(c);
            if(activeBackend==null)promote(c,key);else activeBackend.relocate(()->promote(c,key));
        }catch(GeneralSecurityException|RuntimeException e){throw new IOException("Backup enrollment could not be completed",e);}
    }}
    private static void bootstrap(Context c)throws IOException,GeneralSecurityException{
        // Public package has no supported plaintext predecessor. Unexpected historical
        // directories require explicit review; never copy or delete their contents.
        if(unsupportedOldVault(c))throw new IOException("Unsupported legacy archive; existing files preserved");
        if(Files.exists(portable(c),LinkOption.NOFOLLOW_LINKS)&&Files.exists(runtime(c),LinkOption.NOFOLLOW_LINKS))throw new IOException("Conflicting archive locations");
        if(state(c)==State.RESTORE||state(c)==State.BLOCKED)throw new IOException("Archive recovery required");
        // A successful old-device restore writes the verified device wrap before its state marker.
        if(marker(c,"restoring")&&Files.exists(portable(c),LinkOption.NOFOLLOW_LINKS)&&!marker(c,"confirmed")){
            vault(c).open(key(c)).verifyAll();verifyOrQuarantine(c,repository(c,key(c)));mark(c,"confirmed");
        }
        // Old mandatory-recovery setup was not confirmed: remove its archive from backup
        // eligibility before converting it to ordinary local encryption. No bytes discarded.
        if(Files.exists(portable(c),LinkOption.NOFOLLOW_LINKS)&&!marker(c,"confirmed")){
            if(PortableVault.catalogExists(portable(c)))vault(c).open(key(c)).verifyAll();
            Files.move(portable(c),runtime(c),StandardCopyOption.ATOMIC_MOVE);
        }
        if(state(c)==State.NEW){
            SecretKey key=prepareKey(c);mark(c,"device-initializing");
            PortableVault vault=vault(c);
            if(Files.exists(runtime(c).resolve("portable.wrap"),LinkOption.NOFOLLOW_LINKS)){
                // Interrupted legacy creation had not yet issued a valid recovery file.
                try(PortableVault.Created ignored=vault.resumeInitialCreation(key)){}
            }else vault.resumeDeviceOnlyCreation(key);
        }
        if(marker(c,"confirmed")&&Files.exists(runtime(c),LinkOption.NOFOLLOW_LINKS)){
            try{promote(c,key(c));}
            catch(IOException|GeneralSecurityException unavailable){
                // The already verified local archive must still open if a backup-only
                // relocation is unsupported or temporarily fails. Retry from Settings.
                if(!Files.exists(runtime(c),LinkOption.NOFOLLOW_LINKS)||Files.exists(portable(c),LinkOption.NOFOLLOW_LINKS))throw unavailable;
            }
        }
        if(state(c)==State.MIGRATION_REQUIRED)complete(c);
        if(state(c)!=State.READY)throw new IOException("Protected archive unavailable");
    }
    static LogArchive open(Context c)throws IOException {return open(c,null);}
    /** Only a validated Activity-state export token may survive cold scratch cleanup. */
    static LogArchive open(Context c,String retainedStage)throws IOException {synchronized(LOCK){
        if(opened!=null)return opened;
        try{
            bootstrap(c);
            SecretKey key=key(c);PortableVault vault=vault(c);
            vault.open(key).reconcileOrphans();
            String retained=PickerResumeState.retainedFilename(retainedStage);
            cleanupMatching(local(c).resolve("scratch"),"[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}\\.seal",retained);
            cleanupMatching(local(c).resolve("staging"),"protected-[0-9]+\\.part");
            ProtectedLogRepository repo=repository(c,key);
            verifyOrQuarantine(c,repo);
            Context app=c.getApplicationContext();
            activeBackend=new ProtectedArchiveBackend(repo,app.getNoBackupFilesDir());
            opened=new LogArchive(activeBackend,()->safePreferences(app).getBoolean(LogArchive.AGGRESSIVE_SETTING,LogArchive.AGGRESSIVE_DEFAULT));
            return opened;
        }catch(GeneralSecurityException|RuntimeException e){throw new IOException("Protected archive unavailable",e);}
    }}
    /** Local size of files eligible for Auto Backup, not a claim about cloud success or freshness. */
    static long backupEligibleBytes(Context c)throws IOException{
        long total=0;
        Path wrap=portable(c).resolve("portable.wrap");
        if(Files.isRegularFile(wrap,LinkOption.NOFOLLOW_LINKS))total+=Files.size(wrap);
        for(String sub:new String[]{"records","catalog"}){
            Path directory=portable(c).resolve(sub);
            if(!Files.isDirectory(directory,LinkOption.NOFOLLOW_LINKS))continue;
            try(DirectoryStream<Path> paths=Files.newDirectoryStream(directory)){
                for(Path path:paths)if(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))total+=Files.size(path);
            }
        }
        Path settings=c.getApplicationInfo().dataDir==null?null:Paths.get(c.getApplicationInfo().dataDir,"shared_prefs","safe_report_options.xml");
        if(settings!=null&&Files.isRegularFile(settings,LinkOption.NOFOLLOW_LINKS))total+=Files.size(settings);
        return total;
    }
    static android.content.SharedPreferences safePreferences(Context c){
        synchronized(LOCK){
            android.content.SharedPreferences safe=c.getSharedPreferences("safe_report_options",Context.MODE_PRIVATE);
            android.content.SharedPreferences old=c.getSharedPreferences("report_options",Context.MODE_PRIVATE);
            android.content.SharedPreferences.Editor edit=safe.edit();boolean changed=false;
            for(String name:new String[]{"odometer",LogArchive.AGGRESSIVE_SETTING}){
                if(!safe.contains(name)&&old.contains(name)){
                    Object value=old.getAll().get(name);
                    if(value instanceof Boolean){edit.putBoolean(name,(Boolean)value);changed=true;}
                }
            }
            if(changed)edit.apply();
            return safe;
        }
    }
    private static String preferenceId(String name)throws IOException{
        switch(name){case "signature":return "00000000-0000-0000-0000-000000000002";case "driver":return "00000000-0000-0000-0000-000000000003";default:throw new IOException("Unknown protected preference");}
    }
    static String readPrivatePreference(Context c,String name)throws IOException {synchronized(LOCK){
        if(state(c)!=State.READY)throw new IOException("Protected preferences unavailable");
        try{return readPreference(c,key(c),name);}catch(GeneralSecurityException|RuntimeException e){throw new IOException("Protected preference unavailable");}
    }}
    static void writePrivatePreference(Context c,String name,String value)throws IOException {synchronized(LOCK){
        if(state(c)!=State.READY)throw new IOException("Protected preferences unavailable");
        try{writePreference(c,key(c),name,value);}catch(GeneralSecurityException|RuntimeException e){throw new IOException("Protected preference could not be saved");}
    }}
    private static boolean hasPreference(Context c,String name)throws IOException{
        return Files.exists(local(c).resolve("preferences").resolve(preferenceId(name)+".seal"),LinkOption.NOFOLLOW_LINKS);
    }
    private static String readPreference(Context c,SecretKey key,String name)throws IOException,GeneralSecurityException{
        if(!hasPreference(c,name))return "";
        try(java.nio.channels.SeekableByteChannel channel=vault(c).preferences(key).open(preferenceId(name))){
            if(channel.size()>4096)throw new IOException("Invalid protected preference");byte[] bytes=new byte[(int)channel.size()];
            try{java.nio.ByteBuffer b=java.nio.ByteBuffer.wrap(bytes);while(b.hasRemaining()){if(channel.read(b)<=0)throw new IOException("Protected preference truncated");}
                return new String(bytes,java.nio.charset.StandardCharsets.UTF_8);
            }finally{Arrays.fill(bytes,(byte)0);}
        }
    }
    private static void writePreference(Context c,SecretKey key,String name,String value)throws IOException,GeneralSecurityException{
        if(value==null||value.length()>1024||(name.equals("driver")&&!value.isEmpty()&&!value.matches("[0-9]{1,8}")))throw new IOException("Invalid protected preference");
        byte[] data=value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try{
            ProtectedArchiveStore store=vault(c).preferences(key);String id=preferenceId(name);
            if(hasPreference(c,name))store.replace(id,new ByteArrayInputStream(data));else store.writeNamed(id,new ByteArrayInputStream(data));
            if(!readPreference(c,key,name).equals(value))throw new IOException("Protected preference verification failed");
        }finally{Arrays.fill(data,(byte)0);}
    }
    private static void migratePreferences(Context c,SecretKey key)throws IOException,GeneralSecurityException{
        android.content.SharedPreferences report=c.getSharedPreferences("report_options",Context.MODE_PRIVATE);
        migratePreference(c,key,"signature",Collections.singletonList(report));
        List<android.content.SharedPreferences> driver=new ArrayList<>();
        for(String screen:new String[]{"LogsActivity","ReceiveActivity","DebugLogsActivity"})driver.add(c.getSharedPreferences(screen,Context.MODE_PRIVATE));
        migratePreference(c,key,"driver",driver);
    }
    private static void migratePreference(Context c,SecretKey key,String name,List<android.content.SharedPreferences> old)throws IOException,GeneralSecurityException {
        Set<String> values=new HashSet<>();for(android.content.SharedPreferences p:old)if(p.contains(name)){String value=p.getString(name,"");if(value!=null&&!value.isEmpty())values.add(value);}
        if(values.size()>1)throw new IOException("Conflicting legacy preferences require review");
        if(!values.isEmpty()){
            String value=values.iterator().next();
            if(hasPreference(c,name)){if(!readPreference(c,key,name).equals(value))throw new IOException("Conflicting protected preference requires review");}
            else writePreference(c,key,name,value);
            if(!readPreference(c,key,name).equals(value))throw new IOException("Protected preference verification failed");
        }
        for(android.content.SharedPreferences p:old)if(p.contains(name)&&!p.edit().remove(name).commit())throw new IOException("Legacy preference cleanup incomplete");
    }
    /** Finish device setup without accepting historical plaintext records. */
    static void complete(Context c)throws IOException {synchronized(LOCK){
        if(state(c)!=State.MIGRATION_REQUIRED)throw new IOException("Archive migration unavailable");
        if(unsupportedOldVault(c))throw new IOException("Unsupported legacy archive; existing files preserved");
        try{
            SecretKey key=key(c);PortableVault vault=vault(c);ProtectedLogRepository repo=repository(c,key);
            migratePreferences(c,key);
            if(unsupportedOldVault(c))throw new IOException("Unsupported legacy archive; existing files preserved");
            vault.open(key).reconcileOrphans();
            cleanupMatching(c.getCacheDir().toPath(),"cis-export-(?:filtered|diagnostic)-[0-9]+\\.part");
            mark(c,"ready");
        }catch(GeneralSecurityException|RuntimeException e){throw new IOException("Archive verification or migration could not be completed");}
    }}
    /** Only private exact known temporary names, under the setup/open lock; not secure erasure. */
    private static void cleanupMatching(Path dir,String pattern)throws IOException{cleanupMatching(dir,pattern,null);}
    private static void cleanupMatching(Path dir,String pattern,String retained)throws IOException{
        if(!Files.exists(dir,LinkOption.NOFOLLOW_LINKS))return;
        if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS))throw new IOException("Invalid temporary directory");
        try(DirectoryStream<Path> files=Files.newDirectoryStream(dir)){
            for(Path p:files)if(!p.getFileName().toString().equals(retained)&&p.getFileName().toString().matches(pattern)&&Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS))Files.deleteIfExists(p);
        }
    }
}
