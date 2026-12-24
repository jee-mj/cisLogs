// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.security.GeneralSecurityException;
import java.time.*;
import java.util.*;
import java.util.zip.GZIPOutputStream;

/** Protected repository adapter; no plaintext fallback. */
final class ProtectedArchiveBackend implements LogArchive.Backend {
    private static final Object LOCK=new Object();
    private ProtectedLogRepository repo;
    private final File privateRoot;
    private List<LogArchive.Entry> cachedEntries;
    ProtectedArchiveBackend(ProtectedLogRepository repo,File privateRoot){this.repo=repo;this.privateRoot=privateRoot;}
    interface Work<T>{T run()throws IOException,GeneralSecurityException;}
    private <T>T guarded(Work<T> work)throws IOException{
        synchronized(LOCK){
            try{
                Files.createDirectories(privateRoot.toPath());
                try(FileChannel lock=FileChannel.open(new File(privateRoot,".protected-archive.lock").toPath(),StandardOpenOption.CREATE,StandardOpenOption.WRITE);
                    FileLock ignored=lock.lock()){return work.run();}
            }catch(GeneralSecurityException e){throw new IOException("Protected archive unavailable",e);}
        }
    }
    <T>T exclusive(Work<T> work)throws IOException{return guarded(work);}
    void relocate(Work<ProtectedLogRepository> work)throws IOException{
        guarded(()->{repo=work.run();cachedEntries=null;return null;});
    }
    private String id(LogArchive.Entry e)throws IOException {
        String name=e.zip.getName();if(!name.endsWith(".zip"))throw new IOException("Invalid archive reference");
        String id=name.substring(0,name.length()-4);
        try{if(!UUID.fromString(id).toString().equals(id))throw new IllegalArgumentException();}
        catch(IllegalArgumentException e1){throw new IOException("Invalid archive reference");}
        return id;
    }
    private LogArchive.Entry entry(String id,ProtectedLogRecord record){
        // Logical reference only; no plaintext ZIP exists at this path.
        return new LogArchive.Entry(record.driver,record.date,record.captured,new File(privateRoot,"protected-reference/"+id+".zip"),record.title,record.description);
    }
    public LogArchive.Entry store(String fallback,LocalDate date,LocalDateTime capture,String original,InputStream input,String title,String description,boolean aggressive)throws IOException {
        return guarded(()->{cachedEntries=null;String id=repo.importLogs(input,date,capture,original,fallback,title==null?"":title,description==null?"":description,aggressive);return entry(id,repo.metadata(id));});
    }
    public List<LogArchive.Entry> entries()throws IOException{
        return guarded(()->{
            if(cachedEntries!=null)return new ArrayList<>(cachedEntries);
            List<LogArchive.Entry> all=new ArrayList<>();for(String id:repo.ids())all.add(entry(id,repo.metadata(id)));
            all.sort(Comparator.comparing((LogArchive.Entry e)->e.date).thenComparing(e->e.captured).thenComparing(e->e.zip.getName()).reversed());cachedEntries=new ArrayList<>(all);return all;
        });
    }
    public Set<java.time.LocalDate> markedDates()throws IOException{return guarded(()->repo.markedDates());}
    public Set<java.time.LocalDate> setMarked(java.time.LocalDate date,boolean marked)throws IOException{return guarded(()->repo.setMarked(date,marked));}
    public LogArchive.Entry updateMetadata(LogArchive.Entry e,String title,String desc)throws IOException{
        return guarded(()->{cachedEntries=null;String id=id(e);ProtectedLogRecord old=repo.metadata(id);
            ProtectedLogRecord next=new ProtectedLogRecord(old.driver,old.date,old.captured,title,desc,old.sidecars);repo.update(id,next);return entry(id,next);});
    }
    public LogArchive.Entry updateDetails(LogArchive.Entry e,String title,String desc,byte[] corrections)throws IOException{
        return guarded(()->{String id=id(e);ProtectedLogRecord old=repo.metadata(id);
            Map<String,byte[]> sidecars=new LinkedHashMap<>(old.sidecars);
            if(corrections!=null)mergeSidecars(sidecars,Collections.singletonMap("corrections",corrections));
            ProtectedLogRecord next=new ProtectedLogRecord(old.driver,old.date,old.captured,
                desc==null?old.title:title,desc==null?old.description:desc,sidecars);
            repo.update(id,next);cachedEntries=null;return entry(id,next);});
    }
    public void delete(List<LogArchive.Entry> entries)throws IOException{guarded(()->{cachedEntries=null;List<String> ids=new ArrayList<>();for(LogArchive.Entry e:entries)ids.add(id(e));repo.deleteAll(ids);return null;});}
    public boolean clearData()throws IOException{return guarded(()->{cachedEntries=null;return repo.clearData();});}
    public InputStream openZip(LogArchive.Entry e)throws IOException{return guarded(()->repo.openZip(id(e)));}
    public byte[] readSidecar(LogArchive.Entry e,String kind)throws IOException{
        return guarded(()->{Map<String,byte[]> sidecars=repo.metadata(id(e)).sidecars;byte[] result=sidecars.get(kind+".bak");if(result==null)result=sidecars.get(kind);return result==null?null:result.clone();});
    }
    public void writeSidecar(LogArchive.Entry e,String kind,byte[] value)throws IOException{
        writeSidecars(e,Collections.singletonMap(kind,value));
    }
    public void writeSidecars(LogArchive.Entry e,Map<String,byte[]> values)throws IOException{
        guarded(()->{String id=id(e);ProtectedLogRecord old=repo.metadata(id);Map<String,byte[]> sidecars=new LinkedHashMap<>(old.sidecars);
            mergeSidecars(sidecars,values);
            repo.update(id,new ProtectedLogRecord(old.driver,old.date,old.captured,old.title,old.description,sidecars));return null;});
    }
    private static void mergeSidecars(Map<String,byte[]> sidecars,Map<String,byte[]> values){
        if(values.containsKey("times")&&!values.containsKey("times-derived")){
            sidecars.remove("times-derived");sidecars.remove("times-derived.new");sidecars.remove("times-derived.bak");
        }
        for(Map.Entry<String,byte[]> value:values.entrySet()){
            String kind=value.getKey();sidecars.put(kind,value.getValue().clone());sidecars.remove(kind+".new");sidecars.remove(kind+".bak");
        }
    }
    public void export(List<LogArchive.Entry> entries,LogArchive.Scope scope,OutputStream output,boolean full,boolean aggressive)throws IOException{
        guarded(()->{exportLocked(entries,scope,output,full,aggressive);return null;});
    }
    private void exportLocked(List<LogArchive.Entry> entries,LogArchive.Scope scope,OutputStream output,boolean full,boolean aggressive)throws IOException,GeneralSecurityException {
        Set<java.time.LocalDate> marks=full&&scope==LogArchive.Scope.ALL?repo.markedDates():Collections.emptySet();
        if(entries.isEmpty()&&marks.isEmpty())throw new IOException("No stored logs or calendar marks");
        if(scope.isSingleZip()){
            if(entries.size()!=1||full)throw new IOException("Select one backup");
            repo.exportOrdinary(id(entries.get(0)),output,aggressive);return;
        }
        try(GZIPOutputStream gzip=new GZIPOutputStream(output)){
            if(!marks.isEmpty()){
                byte[] dates=CalendarMarkTransfer.encode(marks);
                LogArchive.writeTarMember(gzip,CalendarMarkTransfer.MEMBER,new ByteArrayInputStream(dates),dates.length,0);
            }
            Set<String> names=new HashSet<>();
            for(LogArchive.Entry e:entries){
                String id=id(e),base=LogArchive.filename(e.driver,e.date,LogArchive.Scope.DAILY,e.captured),name=base;
                for(int n=2;!names.add(name);n++)name=base.replace(".zip","_"+n+".zip");
                long modified=e.captured.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
                if(full){
                    String diagnostic=repo.prepareDiagnostic(id);
                    try{
                        ByteArrayOutputStream meta=new ByteArrayOutputStream();
                        repo.portableMetadata(repo.metadata(id),diagnostic).write(meta);
                        byte[] b=meta.toByteArray();
                        try{LogArchive.writeTarMember(gzip,name+".meta",new ByteArrayInputStream(b),b.length,modified);}
                        finally{Arrays.fill(b,(byte)0);}
                        try(SeekableByteChannel member=repo.openPreparedChannel(diagnostic);InputStream in=Channels.newInputStream(member)){
                            LogArchive.writeTarMember(gzip,name,in,member.size(),modified);
                        }
                    }finally{repo.discardPrepared(diagnostic);}
                }
                else {
                    String stage=repo.prepareOrdinary(id,aggressive);
                    try(SeekableByteChannel member=repo.openPreparedChannel(stage);InputStream in=Channels.newInputStream(member)){
                        LogArchive.writeTarMember(gzip,name,in,member.size(),modified);
                    }finally{repo.discardPrepared(stage);}
                }
            }
            gzip.write(new byte[1024]);
        }
    }
    public LogArchive.DebugImportResult importDebugArchive(InputStream input,boolean restoreCustom)throws IOException{
        return guarded(()->{cachedEntries=null;ProtectedLogRepository.DebugImportResult result=repo.importDebugArchive(input,restoreCustom);return new LogArchive.DebugImportResult(result.imported,result.duplicates,result.omittedAnnotations,result.marksAdded,result.enriched);});
    }
    public String prepareExport(List<LogArchive.Entry> entries,LogArchive.Scope scope,boolean aggressive)throws IOException{
        return guarded(()->repo.prepare(out->exportLocked(entries,scope,out,scope==LogArchive.Scope.ALL,aggressive)));
    }
    public InputStream openPrepared(String id)throws IOException{return guarded(()->repo.openPrepared(id));}
    public void discardPrepared(String id){try{guarded(()->{repo.discardPrepared(id);return null;});}catch(IOException ignored){/* Ciphertext-only orphan; never plaintext. */}}
}
