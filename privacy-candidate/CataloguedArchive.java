// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;

/**
 * Authenticated inventory. A data record is committed only after its ciphertext
 * identity is recorded in the separately authenticated catalogue. Extra files are
 * never accepted as committed; absence/change of any committed file fails closed.
 * Callers must serialise catalogue mutations between process/Activity instances.
 */
final class CataloguedArchive {
    static final String CATALOG_ID="00000000-0000-0000-0000-000000000001";
    private static final int MAGIC_V1=0x43495301,MAGIC_V2=0x43495302,MAGIC=0x43495303,MAX=2000,MAX_HISTORY=20000;
    private static final long MAX_BYTES=512L<<20;
    private final Path recordsPath,quarantinePath;
    private final ProtectedArchiveStore records,catalog,quarantine;
    private static final class Item {
        final String id,physical;final long size;final byte[] digest;
        Item(String id,String physical,long size,byte[] digest){this.id=id;this.physical=physical;this.size=size;this.digest=digest;}
    }
    /** 1=at least one successful source import; 2=full retention promoted. */
    private static final class Inventory extends LinkedHashMap<String,Item>{
        final Map<String,Integer> history=new LinkedHashMap<>();
        final Set<java.time.LocalDate> marks=new TreeSet<>();
    }
    CataloguedArchive(Path portable,Path local,byte[] vault,byte[] dataKey)throws GeneralSecurityException {
        recordsPath=portable.resolve("records");quarantinePath=local.resolve("orphan-quarantine");
        records=new ProtectedArchiveStore(recordsPath,local.resolve("staging"),vault,dataKey);
        catalog=new ProtectedArchiveStore(portable.resolve("catalog"),local.resolve("staging"),vault,dataKey);
        quarantine=new ProtectedArchiveStore(quarantinePath,local.resolve("staging"),vault,dataKey);
    }
    void initialise()throws IOException,GeneralSecurityException{
        Files.createDirectories(recordsPath);
        catalog.writeNamed(CATALOG_ID,new ByteArrayInputStream(encode(new Inventory())));
    }
    synchronized String writeNew(InputStream plain)throws IOException,GeneralSecurityException{return writeNew(out->copy(plain,out));}
    synchronized String writeNew(ProtectedArchiveStore.Writer writer)throws IOException,GeneralSecurityException{return writeNew(writer,null,false);}
    synchronized Set<java.time.LocalDate> markedDates()throws IOException,GeneralSecurityException{return new TreeSet<>(load().marks);}
    synchronized Set<java.time.LocalDate> setMarked(java.time.LocalDate date,boolean marked)throws IOException,GeneralSecurityException{
        CalendarMarkTransfer.validate(date);Inventory index=load();validate(index);
        boolean changed=marked?index.marks.add(date):index.marks.remove(date);
        if(index.marks.size()>CalendarMarkTransfer.MAX_MARKS)throw new IOException("Calendar mark limit exceeded");
        if(changed)commit(index);
        return new TreeSet<>(index.marks);
    }
    synchronized int importHistory(String key)throws IOException,GeneralSecurityException{
        validateImportKey(key);return load().history.getOrDefault(key,0);
    }
    synchronized String writeNew(ProtectedArchiveStore.Writer writer,String importKey,boolean promoted)throws IOException,GeneralSecurityException{
        Inventory index=load();
        if(importKey!=null){validateImportKey(importKey);if(!index.history.containsKey(importKey)&&index.history.size()>=MAX_HISTORY)throw new IOException("Import history limit");}
        else if(promoted)throw new IOException("Invalid retention history");

        if(index.size()>=MAX)throw new IOException("Archive inventory full");
        String id=records.writeNew(writer);
        try{
            index.put(id,item(id,id));
            if(importKey!=null)index.history.put(importKey,promoted||index.history.getOrDefault(importKey,0)==2?2:1);
            commit(index);
            return id;
        }catch(IOException|GeneralSecurityException e){
            // A commit may have succeeded before an I/O exception. Reconcile only if the
            // current authenticated inventory is available and all its committed records verify.
            try{discardKnownUncommitted(id);}catch(IOException|GeneralSecurityException cleanup){e.addSuppressed(cleanup);}
            throw e;
        }
    }
    /** All validated Debug records become visible through one authenticated catalogue commit. */
    synchronized void writeBatch(List<ProtectedArchiveStore.Writer> writers)throws IOException,GeneralSecurityException{
        writeBatch(writers,Collections.emptySet());
    }
    synchronized int writeBatch(List<ProtectedArchiveStore.Writer> writers,Set<java.time.LocalDate> incomingMarks)throws IOException,GeneralSecurityException{
        return writeBatch(writers,incomingMarks,Collections.emptyMap());
    }
    synchronized int writeBatch(List<ProtectedArchiveStore.Writer> writers,Set<java.time.LocalDate> incomingMarks,Map<String,ProtectedArchiveStore.Writer> replacements)throws IOException,GeneralSecurityException{
        Inventory index=load();validate(index);
        int before=index.marks.size();
        for(java.time.LocalDate date:incomingMarks){CalendarMarkTransfer.validate(date);index.marks.add(date);}
        if(index.marks.size()>CalendarMarkTransfer.MAX_MARKS)throw new IOException("Calendar mark limit exceeded");
        int added=index.marks.size()-before;
        if(writers.isEmpty()&&replacements.isEmpty()&&added==0)return 0;
        if(writers.size()>MAX-index.size())throw new IOException("Archive inventory full");
        List<String> created=new ArrayList<>();List<Item> retired=new ArrayList<>();
        for(String id:replacements.keySet()){Item prior=index.get(id);if(prior==null)throw new IOException("Unknown replacement record");retired.add(prior);}
        try{
            long used=0;for(Item i:index.values())used+=i.size;
            for(Item prior:retired){
                String physical=records.writeNew(replacements.get(prior.id));created.add(physical);
                Item item=item(prior.id,physical);used-=prior.size;if(item.size>MAX_BYTES-used)throw new IOException("Archive quota exceeded");
                used+=item.size;index.put(prior.id,item);
            }
            for(ProtectedArchiveStore.Writer writer:writers){
                String id=records.writeNew(writer);created.add(id);
                Item item=item(id,id);if(item.size>MAX_BYTES-used)throw new IOException("Archive quota exceeded");
                used+=item.size;index.put(id,item);
            }
            commit(index);
            for(Item prior:retired)retire(prior);
            return added;
        }catch(IOException|GeneralSecurityException e){
            for(String id:created)try{discardKnownUncommitted(id);}catch(IOException|GeneralSecurityException cleanup){e.addSuppressed(cleanup);}
            throw e;
        }
    }
    synchronized void replace(String id,InputStream plain)throws IOException,GeneralSecurityException{replace(id,out->copy(plain,out));}
    synchronized void replace(String id,ProtectedArchiveStore.Writer writer)throws IOException,GeneralSecurityException{
        Inventory index=load();Item prior=index.get(id);
        if(prior==null)throw new IOException("Record is not in the authenticated inventory");
        verifyItem(prior);
        String physical=records.writeNew(writer);Item replacement=item(id,physical);
        index.put(id,replacement);
        try{commit(index);}catch(IOException|GeneralSecurityException e){
            try{discardKnownUncommitted(physical);}catch(IOException|GeneralSecurityException cleanup){e.addSuppressed(cleanup);}
            throw e;
        }
        retire(prior);
    }
    synchronized void delete(String id)throws IOException,GeneralSecurityException{deleteAll(Collections.singletonList(id));}
    synchronized void deleteAll(Collection<String> ids)throws IOException,GeneralSecurityException{
        if(ids.isEmpty())return;
        Inventory index=load();List<Item> retired=new ArrayList<>();Set<String> seen=new HashSet<>();
        for(String id:ids){
            if(!seen.add(id))throw new IOException("Duplicate deletion reference");
            Item prior=index.get(id);if(prior==null)throw new IOException("Record is not in the authenticated inventory");
            verifyItem(prior);retired.add(prior);
        }
        for(Item prior:retired)index.remove(prior.id);
        // One authenticated logical transaction; never delete a subset before another reference fails.
        commit(index);
        for(Item prior:retired)retire(prior);
    }
    /** Explicit clear: one authenticated catalogue commit also resets import history. */
    synchronized boolean clearData()throws IOException,GeneralSecurityException{
        Inventory previous=load();validate(previous);
        commit(new Inventory());
        for(Item old:previous.values())retire(old);
        // Only this vault's authenticated records are deleted. Foreign or damaged
        // remnants stay untouched and produce an incomplete-cleanup warning.
        boolean live=records.clearAuthenticatedRecords();
        boolean quarantined=quarantine.clearAuthenticatedRecords();
        return live&&quarantined;
    }
    private void retire(Item old) {
        try{Files.deleteIfExists(recordsPath.resolve(old.physical+".seal"));}
        catch(IOException ignored){/* Committed catalogue already excludes it. Reconcile under authenticated inventory next open. */}
    }
    private void discardKnownUncommitted(String physical)throws IOException,GeneralSecurityException{
        Inventory index=load();validate(index);
        if(index.values().stream().anyMatch(item->item.physical.equals(physical)))return;
        try(SeekableByteChannel ignored=records.open(physical)){}
        Files.deleteIfExists(recordsPath.resolve(physical+".seal"));
    }
    synchronized int reconcileOrphans()throws IOException,GeneralSecurityException{
        Inventory index=load();validate(index);
        Set<String> committed=new HashSet<>();for(Item item:index.values())committed.add(item.physical);
        int deleted=0;
        if(!Files.exists(recordsPath,LinkOption.NOFOLLOW_LINKS)&&index.isEmpty())return 0;
        if(!Files.isDirectory(recordsPath,LinkOption.NOFOLLOW_LINKS))throw new IOException("Archive record directory unavailable");
        try(DirectoryStream<Path> stream=Files.newDirectoryStream(recordsPath)){
            for(Path path:stream){
                String n=path.getFileName().toString();
                if(!n.matches("[a-f0-9-]{36}\\.seal")||!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))continue;
                String id=n.substring(0,n.length()-5);if(committed.contains(id))continue;
                // Require this vault's record AEAD and exact physical identity before pruning.
                // Leave unauthenticated/foreign/unknown entries for review rather than deleting.
                try(SeekableByteChannel ignored=records.open(id)){}
                catch(IOException|GeneralSecurityException|RuntimeException invalid){continue;}
                try{
                    // A restored older catalogue may coexist with a newer authenticated record.
                    // It is not a committed member of *this* catalogue, but could be recoverable.
                    // Move it outside the backup allowance, never destroy an unknown generation.
                    Files.createDirectories(quarantinePath);
                    Path target=quarantinePath.resolve(n);
                    if(!Files.exists(target,LinkOption.NOFOLLOW_LINKS)){
                        Files.move(path,target,StandardCopyOption.ATOMIC_MOVE);deleted++;
                    }
                }catch(IOException ignored){/* retry at later verified open */}
            }
        }catch(IOException|DirectoryIteratorException ignored){/* committed inventory already verified; orphan cleanup is best-effort */}
        return deleted;
    }
    private static void copy(InputStream in,OutputStream out)throws IOException{
        byte[] b=new byte[32768];try{for(int n;(n=in.read(b))!=-1;){if(n==0)throw new IOException("Stalled source");out.write(b,0,n);}}finally{Arrays.fill(b,(byte)0);}
    }
    private void commit(Inventory index)throws IOException,GeneralSecurityException{
        long size=0;for(Item i:index.values()){size+=i.size;if(size>MAX_BYTES)throw new IOException("Archive quota exceeded");}
        catalog.replace(CATALOG_ID,new ByteArrayInputStream(encode(index)));
    }
    synchronized SeekableByteChannel open(String id)throws IOException,GeneralSecurityException{
        Map<String,Item> index=load();Item expected=index.get(id);
        if(expected==null)throw new IOException("Record is not in the authenticated inventory");
        verifyItem(expected);return records.open(expected.physical);
    }
    synchronized Set<String> ids()throws IOException,GeneralSecurityException{return new LinkedHashSet<>(load().keySet());}
    synchronized void verifyAll()throws IOException,GeneralSecurityException{validate(load());}
    private void validate(Map<String,Item> index)throws IOException,GeneralSecurityException{
        for(Item expected:index.values()){verifyItem(expected);try(SeekableByteChannel ignored=records.open(expected.physical)){}}
        // Unknown extra records may be interrupted, not yet committed writes. Never expose
        // them and never delete them automatically; they cannot substitute for a missing record.
    }
    private void verifyItem(Item expected)throws IOException,GeneralSecurityException{
        Item actual=item(expected.id,expected.physical);
        if(expected.size!=actual.size||!MessageDigest.isEqual(expected.digest,actual.digest))
            throw new GeneralSecurityException("Archive inventory mismatch");
    }
    private Item item(String id,String physical)throws IOException,GeneralSecurityException{
        requireId(id);requireId(physical);
        Path file=recordsPath.resolve(physical+".seal");
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))throw new IOException("A committed archive record is missing");
        long limit=ProtectedArchiveStore.MAX_RECORD+(1L<<20),size=Files.size(file);
        if(size<=0||size>limit)throw new IOException("Invalid archive record length");
        MessageDigest hash=MessageDigest.getInstance("SHA-256");byte[] b=new byte[32768];long total=0;
        try(InputStream in=Files.newInputStream(file)){for(int n;(n=in.read(b))!=-1;){if(n==0||n>limit-total)throw new IOException("Archive record exceeds bounds");hash.update(b,0,n);total+=n;}}
        if(total!=size)throw new IOException("Archive changed while checking");
        return new Item(id,physical,size,hash.digest());
    }
    private static byte[] encode(Inventory index)throws IOException {
        ByteArrayOutputStream b=new ByteArrayOutputStream();
        try(DataOutputStream out=new DataOutputStream(b)){out.writeInt(index.marks.isEmpty()?MAGIC_V2:MAGIC);out.writeInt(index.size());
            for(Item item:index.values()){out.writeUTF(item.id);out.writeUTF(item.physical);out.writeLong(item.size);out.write(item.digest);}
            out.writeInt(index.history.size());for(Map.Entry<String,Integer> e:index.history.entrySet()){out.writeUTF(e.getKey());out.writeByte(e.getValue());}
            if(!index.marks.isEmpty()){out.writeInt(index.marks.size());for(java.time.LocalDate date:index.marks){CalendarMarkTransfer.validate(date);out.writeUTF(date.toString());}}}
        return b.toByteArray();
    }
    private Inventory load()throws IOException,GeneralSecurityException{
        try(SeekableByteChannel channel=catalog.open(CATALOG_ID);DataInputStream in=new DataInputStream(Channels.newInputStream(channel))){
            if(channel.size()>1048576)throw new IOException("Invalid inventory");
            int magic=in.readInt();if(magic!=MAGIC&&magic!=MAGIC_V2&&magic!=MAGIC_V1)throw new IOException("Invalid inventory");
            int count=in.readInt();if(count<0||count>MAX)throw new IOException("Invalid inventory count");
            Inventory index=new Inventory();Set<String> seen=new HashSet<>();
            long total=0;
            for(int n=0;n<count;n++){String id=in.readUTF();requireId(id);String physical=in.readUTF();requireId(physical);long size=in.readLong();byte[] digest=new byte[32];in.readFully(digest);
                if(size<=0||size>ProtectedArchiveStore.MAX_RECORD+(1L<<20)||size>MAX_BYTES-total||!seen.add(physical)||index.put(id,new Item(id,physical,size,digest))!=null)throw new IOException("Invalid inventory record");
                total+=size;
            }
            if(magic==MAGIC||magic==MAGIC_V2){int history=in.readInt();if(history<0||history>MAX_HISTORY)throw new IOException("Invalid import history");
                for(int i=0;i<history;i++){String key=in.readUTF();validateImportKey(key);int state=in.readUnsignedByte();
                    if((state!=1&&state!=2)||index.history.put(key,state)!=null)throw new IOException("Invalid import history");}}
            if(magic==MAGIC){int marks=in.readInt();if(marks<0||marks>CalendarMarkTransfer.MAX_MARKS)throw new IOException("Invalid calendar mark count");
                for(int i=0;i<marks;i++)if(!index.marks.add(CalendarMarkTransfer.parse(in.readUTF())))throw new IOException("Duplicate calendar mark");}
            if(in.read()!=-1)throw new IOException("Unexpected inventory content");return index;
        }
    }
    private static void validateImportKey(String key)throws IOException{
        if(key==null||!key.matches("[0-9]{1,8}\\|[0-9]{4}-[0-9]{2}-[0-9]{2}"))throw new IOException("Invalid import date identity");
        try{String date=key.substring(key.indexOf('|')+1);if(!java.time.LocalDate.parse(date).toString().equals(date))throw new IllegalArgumentException();}
        catch(RuntimeException e){throw new IOException("Invalid import date identity");}
    }
    private static void requireId(String id)throws IOException {
        try{if(!UUID.fromString(id).toString().equals(id)||CATALOG_ID.equals(id))throw new IllegalArgumentException();}
        catch(IllegalArgumentException e){throw new IOException("Invalid record identity");}
    }
}
