// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import java.io.*;
import java.nio.ByteBuffer;
import java.security.*;
import java.util.*;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

/** Recovery-file and two independent AES-GCM wraps of one random archive data key. */
final class RecoveryEnvelope {
    private static final byte[] MAGIC={'C','I','S','R',1};
    static final int KEY_LENGTH=32,ID_LENGTH=16,FILE_LENGTH=MAGIC.length+ID_LENGTH+KEY_LENGTH;
    static final String ATTACHMENT_FILENAME="cis_logs-recovery.key";
    private static final SecureRandom RNG=new SecureRandom();

    static final class Setup implements AutoCloseable {
        final byte[] id, dataKey, recoveryFile, deviceWrap, recoveryWrap;
        Setup(byte[] id,byte[] dataKey,byte[] recoveryFile,byte[] deviceWrap,byte[] recoveryWrap) {
            this.id=id;this.dataKey=dataKey;this.recoveryFile=recoveryFile;this.deviceWrap=deviceWrap;this.recoveryWrap=recoveryWrap;
        }
        public void close(){Arrays.fill(dataKey,(byte)0);Arrays.fill(recoveryFile,(byte)0);}
    }
    static final class DeviceSetup implements AutoCloseable {
        final byte[] id,dataKey,deviceWrap;
        DeviceSetup(byte[] id,byte[] dataKey,byte[] deviceWrap){this.id=id;this.dataKey=dataKey;this.deviceWrap=deviceWrap;}
        public void close(){Arrays.fill(dataKey,(byte)0);}
    }
    static DeviceSetup createDeviceOnly(SecretKey deviceKey)throws GeneralSecurityException {
        byte[] id=random(ID_LENGTH),data=random(KEY_LENGTH);
        try{return new DeviceSetup(id,data,ArchiveAead.seal(deviceKey,slot(id,"device"),data));}
        catch(GeneralSecurityException|RuntimeException failure){Arrays.fill(data,(byte)0);throw failure;}
    }
    static Setup create(SecretKey deviceKey)throws GeneralSecurityException {
        byte[] id=random(ID_LENGTH), data=random(KEY_LENGTH), recovery=random(KEY_LENGTH);
        try{
            byte[] deviceWrap=ArchiveAead.seal(deviceKey,slot(id,"device"),data);
            byte[] recoveryWrap=ArchiveAead.seal(new SecretKeySpec(recovery,"AES"),slot(id,"recovery"),data);
            return new Setup(id,data,ByteBuffer.allocate(FILE_LENGTH).put(MAGIC).put(id).put(recovery).array(),deviceWrap,recoveryWrap);
        }catch(GeneralSecurityException|RuntimeException failure){Arrays.fill(data,(byte)0);throw failure;}
        finally{Arrays.fill(recovery,(byte)0);}
    }
    static final class Recovery implements AutoCloseable {
        final byte[] file,wrap;
        Recovery(byte[] file,byte[] wrap){this.file=file;this.wrap=wrap;}
        @Override public void close(){Arrays.fill(file,(byte)0);}
    }
    /** Only the caller's verified empty, unconfirmed setup may rotate a recovery envelope. */
    static Recovery reissue(byte[] id,byte[] dataKey)throws GeneralSecurityException {
        if(id.length!=ID_LENGTH||dataKey.length!=KEY_LENGTH)throw new GeneralSecurityException("Invalid vault identity");
        byte[] recovery=random(KEY_LENGTH);
        try{return new Recovery(ByteBuffer.allocate(FILE_LENGTH).put(MAGIC).put(id).put(recovery).array(),
            ArchiveAead.seal(new SecretKeySpec(recovery,"AES"),slot(id,"recovery"),dataKey));}
        finally{Arrays.fill(recovery,(byte)0);}
    }
    static byte[] recover(byte[] expectedId,byte[] recoveryFile,byte[] recoveryWrap)throws GeneralSecurityException {
        if(expectedId.length!=ID_LENGTH||recoveryFile.length!=FILE_LENGTH||!Arrays.equals(MAGIC,Arrays.copyOf(recoveryFile,MAGIC.length))
            ||!MessageDigest.isEqual(expectedId,Arrays.copyOfRange(recoveryFile,MAGIC.length,MAGIC.length+ID_LENGTH)))
            throw new GeneralSecurityException("Invalid recovery file");
        byte[] key=Arrays.copyOfRange(recoveryFile,MAGIC.length+ID_LENGTH,FILE_LENGTH);
        try{return open(new SecretKeySpec(key,"AES"),slot(expectedId,"recovery"),recoveryWrap);}
        finally{Arrays.fill(key,(byte)0);}
    }
    static byte[] unwrapDevice(SecretKey key,byte[] id,byte[] wrapped)throws GeneralSecurityException {
        return open(key,slot(id,"device"),wrapped);
    }
    static byte[] rewrapDevice(SecretKey next,byte[] id,byte[] dataKey)throws GeneralSecurityException {
        if(dataKey.length!=KEY_LENGTH)throw new GeneralSecurityException("Invalid archive key");
        return ArchiveAead.seal(next,slot(id,"device"),dataKey);
    }
    static byte[] readRecoveryFile(InputStream in)throws IOException {
        byte[] value=new byte[FILE_LENGTH];int used=0;
        while(used<value.length){int n=in.read(value,used,value.length-used);if(n<0)break;if(n==0)throw new IOException("Invalid recovery file");used+=n;}
        if(used!=value.length||in.read()!=-1){Arrays.fill(value,(byte)0);throw new IOException("Invalid recovery file");}
        return value;
    }
    private static byte[] open(SecretKey key,String slot,byte[] wrapped)throws GeneralSecurityException {
        // One-shot AEAD is intentionally confined to the fixed-size random key envelope.
        if(wrapped.length!=5+12+KEY_LENGTH+16)throw new GeneralSecurityException("Invalid key envelope");
        byte[] data=ArchiveAead.open(key,slot,wrapped);
        if(data.length!=KEY_LENGTH){Arrays.fill(data,(byte)0);throw new GeneralSecurityException("Invalid archive key");}
        return data;
    }
    private static String slot(byte[] id,String name)throws GeneralSecurityException {
        if(id.length!=ID_LENGTH)throw new GeneralSecurityException("Invalid vault identity");
        StringBuilder hex=new StringBuilder(32);for(byte b:id)hex.append(String.format(Locale.ROOT,"%02x",b&255));
        return hex+"-"+name;
    }
    private static byte[] random(int n){byte[] b=new byte[n];RNG.nextBytes(b);return b;}
}
