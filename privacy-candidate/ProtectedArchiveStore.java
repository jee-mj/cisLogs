// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import com.google.crypto.tink.StreamingAead;
import com.google.crypto.tink.InsecureSecretKeyAccess;
import com.google.crypto.tink.streamingaead.AesGcmHkdfStreamingKey;
import com.google.crypto.tink.streamingaead.AesGcmHkdfStreamingParameters;
import com.google.crypto.tink.streamingaead.subtle.AesGcmHkdfStreamingAead;
import com.google.crypto.tink.util.SecretBytes;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;

/** Testable encrypted storage primitive. Only ciphertext is written to the filesystem. */
final class ProtectedArchiveStore {
    static final long MAX_RECORD=(64L<<20)+(256L<<10);
    private static final int SEGMENT=1<<20;
    private static final byte[] FORMAT="cisLogs-record-v1".getBytes(StandardCharsets.US_ASCII);
    private final Path root,staging;
    private final long maxBytes;
    private final byte[] vault;
    private final StreamingAead aead;

    ProtectedArchiveStore(Path root,byte[] vault,byte[] dataKey)throws GeneralSecurityException {
        this(root,root.resolveSibling(root.getFileName()+"-staging"),vault,dataKey,MAX_RECORD);
    }
    ProtectedArchiveStore(Path root,Path staging,byte[] vault,byte[] dataKey)throws GeneralSecurityException {this(root,staging,vault,dataKey,MAX_RECORD);}
    ProtectedArchiveStore(Path root,Path staging,byte[] vault,byte[] dataKey,long maxBytes)throws GeneralSecurityException {
        if(vault.length!=RecoveryEnvelope.ID_LENGTH||dataKey.length!=RecoveryEnvelope.KEY_LENGTH)throw new GeneralSecurityException("Invalid vault");
        if(maxBytes<1||maxBytes>(600L<<20))throw new GeneralSecurityException("Invalid store bound");
        this.root=root;this.staging=staging;this.maxBytes=maxBytes;this.vault=vault.clone();
        AesGcmHkdfStreamingParameters params=AesGcmHkdfStreamingParameters.builder()
            .setKeySizeBytes(32).setDerivedAesGcmKeySizeBytes(32)
            .setHkdfHashType(AesGcmHkdfStreamingParameters.HashType.SHA256)
            .setCiphertextSegmentSizeBytes(SEGMENT).build();
        aead=AesGcmHkdfStreamingAead.create(AesGcmHkdfStreamingKey.create(params,
            SecretBytes.copyFrom(dataKey,InsecureSecretKeyAccess.get())));
    }
    interface Writer {void write(OutputStream output)throws IOException,GeneralSecurityException;}
    String writeNew(InputStream plain)throws IOException,GeneralSecurityException {return writeNew(out->copy(plain,out));}
    String writeNew(Writer writer)throws IOException,GeneralSecurityException {
        String id=UUID.randomUUID().toString();write(id,writer,false);return id;
    }
    synchronized void writeNamed(String id,InputStream plain)throws IOException,GeneralSecurityException {write(id,out->copy(plain,out),false);}
    synchronized void replace(String id,InputStream plain)throws IOException,GeneralSecurityException {write(id,out->copy(plain,out),true);}
    synchronized void discardTemporary(String id)throws IOException{Files.deleteIfExists(path(id));}
    /** Explicit archive-clear action only, under the owning backend lock. */
    synchronized boolean clearAuthenticatedRecords(){
        if(!Files.exists(root,LinkOption.NOFOLLOW_LINKS))return true;
        if(!Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS))return false;
        boolean complete=true;
        try(DirectoryStream<Path> files=Files.newDirectoryStream(root)){
            for(Path file:files){
                String name=file.getFileName().toString();
                if(!name.matches("[a-f0-9-]{36}\\.seal")||!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)){complete=false;continue;}
                String id=name.substring(0,36);
                try(SeekableByteChannel verified=open(id)){}catch(IOException|GeneralSecurityException|RuntimeException invalid){complete=false;continue;}
                try{discardTemporary(id);}catch(IOException failure){complete=false;}
            }
        }catch(IOException|DirectoryIteratorException failure){complete=false;}
        return complete;
    }
    /** Shared staging may hold an active preference write; never delete it here. */
    synchronized boolean stagingEmpty(){
        if(!Files.exists(staging,LinkOption.NOFOLLOW_LINKS))return true;
        if(!Files.isDirectory(staging,LinkOption.NOFOLLOW_LINKS))return false;
        try(DirectoryStream<Path> files=Files.newDirectoryStream(staging)){return !files.iterator().hasNext();}
        catch(IOException|DirectoryIteratorException failure){return false;}
    }
    private static void copy(InputStream plain,OutputStream out)throws IOException{
        byte[] buffer=new byte[32768];try{for(int n;(n=plain.read(buffer))!=-1;){if(n==0)throw new IOException("Stalled source");out.write(buffer,0,n);}}
        finally{Arrays.fill(buffer,(byte)0);}
    }
    private synchronized void write(String id,Writer writer,boolean replace)throws IOException,GeneralSecurityException {
        Files.createDirectories(root);Files.createDirectories(staging);Path dest=path(id);
        if(replace&&!Files.isRegularFile(dest,LinkOption.NOFOLLOW_LINKS))throw new IOException("Missing record");
        if(!replace&&Files.exists(dest))throw new IOException("Record already exists");
        Path pending=Files.createTempFile(staging,"protected-",".part");
        try{
            MessageDigest digest=MessageDigest.getInstance("SHA-256");
            try(OutputStream raw=Files.newOutputStream(pending);OutputStream sealed=aead.newEncryptingStream(raw,aad(id))){
                OutputStream bounded=new OutputStream(){
                    long total=0;
                    public void write(int value)throws IOException{if(total==maxBytes)throw new IOException("Record size limit");sealed.write(value);digest.update((byte)value);total++;}
                    public void write(byte[] b,int off,int n)throws IOException{if(n<0||n>maxBytes-total)throw new IOException("Record size limit");sealed.write(b,off,n);digest.update(b,off,n);total+=n;}
                    // The producer may close its zip/gzip wrapper; ownership of the encrypted stream remains here.
                    public void close()throws IOException{flush();}
                    public void flush()throws IOException{sealed.flush();}
                };
                writer.write(bounded);
            }
            try(FileChannel file=FileChannel.open(pending,StandardOpenOption.WRITE)){file.force(true);}
            try(SeekableByteChannel channel=validated(pending,id)){
                MessageDigest verified=MessageDigest.getInstance("SHA-256");ByteBuffer b=ByteBuffer.allocate(32768);
                try{while(channel.read(b)>=0){b.flip();verified.update(b);b.clear();}}
                finally{Arrays.fill(b.array(),(byte)0);}
                if(!MessageDigest.isEqual(digest.digest(),verified.digest()))throw new GeneralSecurityException("Record verification failed");
            }
            if(replace)Files.move(pending,dest,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            else Files.move(pending,dest,StandardCopyOption.ATOMIC_MOVE);
            // Directory durability after rename is filesystem/platform dependent; never promise power-loss durability without Android tests.
        }finally{Files.deleteIfExists(pending);}
    }
    SeekableByteChannel open(String id)throws IOException,GeneralSecurityException {return validated(path(id),id);}
    private SeekableByteChannel validated(Path file,String id)throws IOException,GeneralSecurityException {
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))throw new IOException("Record missing");
        FileChannel raw=FileChannel.open(file,StandardOpenOption.READ);
        SeekableByteChannel clear=null;
        try{
            if(raw.size()>maxBytes+(1<<20))throw new IOException("Sealed record too large");
            clear=aead.newSeekableDecryptingChannel(raw,aad(id));
            ByteBuffer b=ByteBuffer.allocate(32768);long total=0;
            try{while(true){int n=clear.read(b);if(n<0)break;if(n==0||n>maxBytes-total)throw new IOException("Record exceeds bounds");total+=n;b.clear();}}
            finally{Arrays.fill(b.array(),(byte)0);}
            // Verify every segment and the authentic final segment before returning any plaintext.
            if(clear.size()!=total)throw new IOException("Record length mismatch");
            clear.position(0);return clear;
        }catch(IOException|GeneralSecurityException|RuntimeException failure){if(clear!=null)clear.close();else raw.close();throw failure;}
    }
    void verifyAll()throws IOException,GeneralSecurityException {
        if(!Files.isDirectory(root))throw new IOException("Archive unavailable");
        try(DirectoryStream<Path> stream=Files.newDirectoryStream(root)){
            int count=0;long total=0;
            for(Path file:stream){
                String name=file.getFileName().toString();
                if(!name.matches("[a-f0-9-]{36}\\.seal"))throw new IOException("Unexpected backup member");
                if(++count>2000||Files.size(file)>MAX_RECORD+(1<<20)|| (total+=Files.size(file))>(512L<<20))throw new IOException("Archive exceeds bounds");
                try(SeekableByteChannel ignored=open(name.substring(0,36))){}
            }
        }
    }
    private Path path(String id)throws IOException {
        try{if(!UUID.fromString(id).toString().equals(id))throw new IllegalArgumentException();}
        catch(IllegalArgumentException e){throw new IOException("Invalid record identity");}
        return root.resolve(id+".seal");
    }
    private byte[] aad(String id)throws IOException {
        path(id);return ByteBuffer.allocate(FORMAT.length+vault.length+36).put(FORMAT).put(vault).put(id.getBytes(StandardCharsets.US_ASCII)).array();
    }
}
