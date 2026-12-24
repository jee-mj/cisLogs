// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import javax.crypto.SecretKey;

/**
 * Candidate portable backup layout. Recovery attachment is never stored here.
 * The Android backup allowlist includes only portable.wrap and records/.
 * local/ belongs in noBackupFilesDir. A partial setup fails closed rather than
 * provisioning a replacement key over existing ciphertext.
 */
final class PortableVault {
    private static final byte[] MAGIC={'C','I','S','V',1};
    private static final int WRAP_SIZE=5+12+32+16;
    private static final int ENVELOPE_SIZE=MAGIC.length+RecoveryEnvelope.ID_LENGTH+WRAP_SIZE;
    private final Path portable,local;
    private final boolean deviceOnly;
    PortableVault(Path portable,Path local){this(portable,local,false);}
    PortableVault(Path portable,Path local,boolean deviceOnly){this.portable=portable;this.local=local;this.deviceOnly=deviceOnly;}
    static boolean catalogExists(Path dir){return Files.isRegularFile(dir.resolve("catalog").resolve(CataloguedArchive.CATALOG_ID+".seal"),LinkOption.NOFOLLOW_LINKS);}
    /** Journal-owned local-only creation. A recovery secret is not generated. */
    synchronized void resumeDeviceOnlyCreation(SecretKey deviceKey)throws IOException,GeneralSecurityException{
        if(!deviceOnly)throw new IOException("Expected excluded device vault");
        Files.createDirectories(local);Files.createDirectories(portable);
        requireLayout(portable,new HashSet<>(Arrays.asList("records","catalog")),null);
        requireLayout(local,new HashSet<>(Arrays.asList("device.wrap","staging")),"key-wrap-[0-9]+\\.part|recovery-wrap-[0-9]+\\.part");
        requireLayout(portable.resolve("records"),Collections.emptySet(),null);
        requireLayout(portable.resolve("catalog"),Collections.emptySet(),null);
        requireLayout(local.resolve("staging"),Collections.emptySet(),"protected-[0-9]+\\.part");
        Path device=local.resolve("device.wrap");
        if(!Files.exists(device,LinkOption.NOFOLLOW_LINKS)){
            try(RecoveryEnvelope.DeviceSetup keys=RecoveryEnvelope.createDeviceOnly(deviceKey)){
                writeNew(device,pack(keys.id,keys.deviceWrap));store(keys.id,keys.dataKey).initialise();
            }
        }else{
            byte[][] d=read(device);byte[] data=RecoveryEnvelope.unwrapDevice(deviceKey,d[0],d[1]);
            try{store(d[0],data).initialise();}finally{Arrays.fill(data,(byte)0);}
        }
    }
    /** A local-only vault may prepare/reissue a pending recovery wrap, never an enrolled backup. */
    synchronized byte[] prepareRecovery(SecretKey deviceKey)throws IOException,GeneralSecurityException{
        if(!deviceOnly)throw new IOException("Recovery enrollment already completed");
        byte[][] d=deviceSlot();
        byte[] data=RecoveryEnvelope.unwrapDevice(deviceKey,d[0],d[1]);
        try{
            store(d[0],data).verifyAll();
            try(RecoveryEnvelope.Recovery r=RecoveryEnvelope.reissue(d[0],data)){
                Path target=portable.resolve("portable.wrap");
                if(Files.exists(target,LinkOption.NOFOLLOW_LINKS))replaceWrap(target,pack(d[0],r.wrap));
                else writeNew(target,pack(d[0],r.wrap));
                return r.file.clone();
            }
        }finally{Arrays.fill(data,(byte)0);}
    }
    /** Construct destination handles before atomic renaming; no target files are created here. */
    synchronized ProtectedLogRepository prepareRelocation(SecretKey deviceKey,Path destination)throws IOException,GeneralSecurityException{
        if(!deviceOnly||!Files.isRegularFile(portable.resolve("portable.wrap"),LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Recovery wrap unavailable");
        byte[][] d=deviceSlot();
        if(!MessageDigest.isEqual(read(portable.resolve("portable.wrap"))[0],d[0]))throw new GeneralSecurityException("Archive identity mismatch");
        byte[] data=RecoveryEnvelope.unwrapDevice(deviceKey,d[0],d[1]);
        try{
            return new ProtectedLogRepository(new CataloguedArchive(destination,local,d[0],data),
                new ProtectedArchiveStore(local.resolve("scratch"),local.resolve("staging"),d[0],data,600L<<20));
        }finally{Arrays.fill(data,(byte)0);}
    }
    private byte[][] deviceSlot()throws IOException,GeneralSecurityException{
        byte[][] d=read(local.resolve("device.wrap"));
        Path recovery=portable.resolve("portable.wrap");
        if(!deviceOnly){
            byte[][] p=read(recovery);
            if(!MessageDigest.isEqual(p[0],d[0]))throw new GeneralSecurityException("Archive identity mismatch");
        }
        return d;
    }
    static final class Created implements AutoCloseable {
        final CataloguedArchive records;final byte[] recoveryFile;
        Created(CataloguedArchive records,byte[] file){this.records=records;this.recoveryFile=file;}
        @Override public void close(){Arrays.fill(recoveryFile,(byte)0);}
    }
    /** Do not call unless user explicitly starts setup, and no encrypted archive already exists. */
    synchronized Created create(SecretKey deviceKey)throws IOException,GeneralSecurityException {
        if(Files.exists(portable)||Files.exists(local))throw new IOException("Existing or unfinished archive: recovery required");
        return resumeInitialCreation(deviceKey);
    }
    /**
     * Resume only a locally journalled initial setup. No record or established catalogue is
     * replaced. Before catalogue creation no recovery file was handed to the user.
     */
    synchronized Created resumeInitialCreation(SecretKey deviceKey)throws IOException,GeneralSecurityException {
        Files.createDirectories(local);Files.createDirectories(portable);
        requireLayout(portable,new HashSet<>(Arrays.asList("portable.wrap","records","catalog")),null);
        requireLayout(local,new HashSet<>(Arrays.asList("device.wrap","staging")),"key-wrap-[0-9]+\\.part|recovery-wrap-[0-9]+\\.part");
        requireLayout(portable.resolve("records"),Collections.emptySet(),null);
        requireLayout(portable.resolve("catalog"),Collections.emptySet(),null);
        requireLayout(local.resolve("staging"),Collections.emptySet(),"protected-[0-9]+\\.part");
        Path device=local.resolve("device.wrap"),recovery=portable.resolve("portable.wrap");
        if(!Files.exists(device,LinkOption.NOFOLLOW_LINKS)){
            if(Files.exists(recovery,LinkOption.NOFOLLOW_LINKS))throw new IOException("Unexpected initial recovery slot");
            try(RecoveryEnvelope.Setup keys=RecoveryEnvelope.create(deviceKey)){
                writeNew(device,pack(keys.id,keys.deviceWrap));
                writeNew(recovery,pack(keys.id,keys.recoveryWrap));
                CataloguedArchive records=store(keys.id,keys.dataKey);records.initialise();
                return new Created(records,keys.recoveryFile.clone());
            }
        }
        byte[][] d=read(device);
        if(Files.exists(recovery,LinkOption.NOFOLLOW_LINKS)&&!MessageDigest.isEqual(read(recovery)[0],d[0]))
            throw new GeneralSecurityException("Archive identity mismatch");
        byte[] data=RecoveryEnvelope.unwrapDevice(deviceKey,d[0],d[1]);
        try(RecoveryEnvelope.Recovery keys=RecoveryEnvelope.reissue(d[0],data)){
            if(Files.exists(recovery,LinkOption.NOFOLLOW_LINKS))replaceWrap(recovery,pack(d[0],keys.wrap));
            else writeNew(recovery,pack(d[0],keys.wrap));
            CataloguedArchive records=store(d[0],data);records.initialise();
            return new Created(records,keys.file.clone());
        }finally{Arrays.fill(data,(byte)0);}
    }
    private static void requireLayout(Path dir,Set<String> allowed,String temporary)throws IOException{
        if(!Files.exists(dir,LinkOption.NOFOLLOW_LINKS))return;
        if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS))throw new IOException("Invalid initial archive directory");
        try(DirectoryStream<Path> paths=Files.newDirectoryStream(dir)){
            for(Path path:paths){
                String name=path.getFileName().toString();
                if(allowed.contains(name))continue;
                if(temporary==null||!name.matches(temporary)||!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Unexpected initial archive member");
            }
        }
    }
    private void replaceWrap(Path target,byte[] value)throws IOException{
        Path tmp=Files.createTempFile(local,"recovery-wrap-",".part");
        try{
            try(FileOutputStream out=new FileOutputStream(tmp.toFile())){out.write(value);out.getFD().sync();}
            Files.move(tmp,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }finally{Files.deleteIfExists(tmp);}
    }
    synchronized CataloguedArchive open(SecretKey deviceKey)throws IOException,GeneralSecurityException {
        byte[][] d=deviceSlot();
        byte[] data=RecoveryEnvelope.unwrapDevice(deviceKey,d[0],d[1]);
        try{return store(d[0],data);}finally{Arrays.fill(data,(byte)0);}
    }
    /** Excluded scratch storage; never copy raw imports or export plaintext to disk. */
    synchronized ProtectedArchiveStore stage(SecretKey deviceKey)throws IOException,GeneralSecurityException {
        byte[][] d=deviceSlot();
        byte[] data=RecoveryEnvelope.unwrapDevice(deviceKey,d[0],d[1]);
        try{return new ProtectedArchiveStore(local.resolve("scratch"),local.resolve("staging"),d[0],data,600L<<20);}
        finally{Arrays.fill(data,(byte)0);}
    }
    /** Sensitive UI preferences use distinct reserved record IDs; excluded from backup. */
    synchronized ProtectedArchiveStore preferences(SecretKey deviceKey)throws IOException,GeneralSecurityException {
        byte[][] d=deviceSlot();
        byte[] data=RecoveryEnvelope.unwrapDevice(deviceKey,d[0],d[1]);
        try{return new ProtectedArchiveStore(local.resolve("preferences"),local.resolve("staging"),d[0],data);}
        finally{Arrays.fill(data,(byte)0);}
    }
    /** UI must additionally check the local unconfirmed marker. Never rotate a nonempty catalogue. */
    synchronized byte[] reissueForEmpty(SecretKey deviceKey)throws IOException,GeneralSecurityException {
        byte[][] p=read(portable.resolve("portable.wrap")),d=read(local.resolve("device.wrap"));
        if(!MessageDigest.isEqual(p[0],d[0]))throw new GeneralSecurityException("Archive identity mismatch");
        byte[] data=RecoveryEnvelope.unwrapDevice(deviceKey,d[0],d[1]);
        try{
            CataloguedArchive records=store(d[0],data);
            if(!records.ids().isEmpty())throw new IOException("Cannot rotate recovery file for an existing archive");
            records.verifyAll();
            try(RecoveryEnvelope.Recovery recovery=RecoveryEnvelope.reissue(d[0],data)){
                Path tmp=Files.createTempFile(local,"recovery-wrap-",".part");
                try{
                    try(FileOutputStream out=new FileOutputStream(tmp.toFile())){out.write(pack(d[0],recovery.wrap));out.getFD().sync();}
                    Files.move(tmp,portable.resolve("portable.wrap"),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                }finally{Files.deleteIfExists(tmp);}
                return recovery.file.clone();
            }
        }finally{Arrays.fill(data,(byte)0);}
    }
    synchronized void verifyRecoveryFile(SecretKey deviceKey,InputStream keyFile)throws IOException,GeneralSecurityException {
        byte[][] p=read(portable.resolve("portable.wrap")),d=read(local.resolve("device.wrap"));
        if(!MessageDigest.isEqual(p[0],d[0]))throw new GeneralSecurityException("Archive identity mismatch");
        byte[] file=RecoveryEnvelope.readRecoveryFile(keyFile),data=null,existing=null;
        try{
            data=RecoveryEnvelope.recover(p[0],file,p[1]);
            existing=RecoveryEnvelope.unwrapDevice(deviceKey,d[0],d[1]);
            if(!MessageDigest.isEqual(data,existing))throw new GeneralSecurityException("Recovery file mismatch");
        }finally{Arrays.fill(file,(byte)0);if(data!=null)Arrays.fill(data,(byte)0);if(existing!=null)Arrays.fill(existing,(byte)0);}
    }
    /** Restore into a fresh local key slot only. No existing data is replaced. */
    synchronized CataloguedArchive restore(SecretKey deviceKey,InputStream keyFile)throws IOException,GeneralSecurityException {
        if(Files.exists(local.resolve("device.wrap")))throw new IOException("Do not overwrite an existing device archive");
        byte[][] p=read(portable.resolve("portable.wrap"));
        byte[] file=RecoveryEnvelope.readRecoveryFile(keyFile),data=null;
        try{
            data=RecoveryEnvelope.recover(p[0],file,p[1]);
            CataloguedArchive records=store(p[0],data);
            records.verifyAll(); // authenticate every record before accepting the restored key slot
            Files.createDirectories(local);
            writeNew(local.resolve("device.wrap"),pack(p[0],RecoveryEnvelope.rewrapDevice(deviceKey,p[0],data)));
            return records;
        }finally{Arrays.fill(file,(byte)0);if(data!=null)Arrays.fill(data,(byte)0);}
    }
    private CataloguedArchive store(byte[] id,byte[] key)throws GeneralSecurityException {
        return new CataloguedArchive(portable,local,id,key);
    }
    private static byte[] pack(byte[] id,byte[] wrap)throws IOException {
        if(id.length!=RecoveryEnvelope.ID_LENGTH||wrap.length!=WRAP_SIZE)throw new IOException("Invalid envelope");
        return ByteBuffer.allocate(ENVELOPE_SIZE).put(MAGIC).put(id).put(wrap).array();
    }
    private static byte[][] read(Path file)throws IOException {
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)||Files.size(file)!=ENVELOPE_SIZE)throw new IOException("Archive key unavailable");
        byte[] all=Files.readAllBytes(file);
        if(all.length!=ENVELOPE_SIZE||!Arrays.equals(MAGIC,Arrays.copyOf(all,MAGIC.length)))throw new IOException("Invalid archive key envelope");
        return new byte[][]{Arrays.copyOfRange(all,MAGIC.length,MAGIC.length+RecoveryEnvelope.ID_LENGTH),Arrays.copyOfRange(all,MAGIC.length+RecoveryEnvelope.ID_LENGTH,all.length)};
    }
    private void writeNew(Path target,byte[] value)throws IOException {
        if(Files.exists(target))throw new IOException("Existing archive key slot");
        // All temporary ciphertext is in the excluded local directory.
        Path tmp=Files.createTempFile(local,"key-wrap-",".part");
        try{
            try(FileOutputStream out=new FileOutputStream(tmp.toFile())){out.write(value);out.getFD().sync();}
            Files.move(tmp,target,StandardCopyOption.ATOMIC_MOVE);
        }finally{Files.deleteIfExists(tmp);}
    }
}
