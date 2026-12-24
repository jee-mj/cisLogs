// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import java.io.*;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.regex.*;

/** Encrypted import, export and migration. */
final class ProtectedLogRepository {
    private static final Pattern DRIVER=Pattern.compile("(?i)(?:^|[>\\r\\n])\\h*Driver\\h+No\\h*:\\h*([0-9]{1,8})(?=\\h|[<\\r\\n]|$)");
    private static final Pattern FILENAME=Pattern.compile("^([0-9]{1,8})_logs(?: \\([0-9]+\\))?\\.zip$",Pattern.CASE_INSENSITIVE);
    private final CataloguedArchive archive;
    private final ProtectedArchiveStore stage;
    static final String PRIVACY_POLICY="typed-v2";
    static final class PrivacyPolicyException extends IOException { PrivacyPolicyException(){super("Unsupported archive privacy policy; records preserved");} }
    static byte[] privacyPolicy(){return PRIVACY_POLICY.getBytes(StandardCharsets.US_ASCII);}
    void verifyPrivacyPolicy()throws IOException,GeneralSecurityException{
        for(String id:ids())if(!Arrays.equals(metadata(id).sidecars.get("privacy-policy"),privacyPolicy()))
            throw new PrivacyPolicyException();
    }
    ProtectedLogRepository(CataloguedArchive archive,ProtectedArchiveStore stage){this.archive=archive;this.stage=stage;}

    synchronized String importLogs(InputStream input,LocalDate date,LocalDateTime captured,String filename,String fallback,String title,String description,boolean aggressive)throws IOException,GeneralSecurityException{
        String raw=stage.writeNew(out->copy(input,out,64L<<20));
        try(ProtectedZipSource zip=new ProtectedZipSource(stage.open(raw))){
            String driver=embeddedDriver(zip);
            if(driver==null&&filename!=null){Matcher m=FILENAME.matcher(filename);if(m.matches())driver=m.group(1);}
            if(driver==null)driver=fallback;
            if(driver==null||!driver.matches("[0-9]{1,8}"))throw new LogArchive.MissingDriverException();
            boolean reportOnly=reportOnly(zip);
            String key=reportOnly?null:importKey(driver,date);
            int history=reportOnly?0:archive.importHistory(key);
            boolean seen=history!=0||(!reportOnly&&hasPreviousSource(driver,date));
            boolean full=!reportOnly&&(history==2||(aggressive&&seen));
            Map<String,byte[]> policy=new LinkedHashMap<>();
            policy.put("privacy-policy",privacyPolicy());
            if(!reportOnly){
                // A separate encrypted input pass derives only confirmed lexical endpoints.
                // No mapping or additional site names survive the import.
                try(InputStream rawForLabels=Channels.newInputStream(stage.open(raw))){
                    byte[] labels=local.couriertimes.cislogs.report.EndpointLabels.capture(rawForLabels,date);
                    if(labels!=null)policy.put("endpoint-labels",labels);
                }
            }
        policy.put("import-kind",(reportOnly?"report":"source").getBytes(StandardCharsets.US_ASCII));
            policy.put("retention-mode",(full?"full":aggressive?"aggressive":"baseline").getBytes(StandardCharsets.US_ASCII));
            ProtectedLogRecord metadata=new ProtectedLogRecord(driver,date,captured,title,description,policy);
            // The encrypted catalogue commits this source record and its scoped repeat state together.
            return archive.writeNew(out->{metadata.write(out);if(full)LogExportFilter.writeRich(zip,zipBound(out),date);else LogExportFilter.write(zip,zipBound(out),date,aggressive);},key,full);
        }finally{stage.discardTemporary(raw);}
    }
    private static String importKey(String driver,LocalDate date){return driver+"|"+date;}
    private static boolean reportOnly(LogExportFilter.Source zip)throws IOException{
        int files=0;boolean report=false;
        for(LogExportFilter.Member member:zip.members())if(!member.directory()){
            files++;report|=member.name().equals("cisExport-report.txt");
        }
        return files==1&&report;
    }
    // Compatibility with records created before the catalogue's history field: inspect
    // matching committed sources, not finished report-only backups or a different driver.
    private boolean hasPreviousSource(String driver,LocalDate date)throws IOException,GeneralSecurityException{
        for(String id:archive.ids()){
            ProtectedLogRecord record=metadata(id);
            if(!record.driver.equals(driver)||!record.date.equals(date))continue;
            if(record.sidecars.containsKey("debug-restored"))continue;
            byte[] kind=record.sidecars.get("import-kind");
            if(kind!=null){if(new String(kind,StandardCharsets.US_ASCII).equals("source"))return true;continue;}
            SeekableByteChannel channel=archive.open(id);
            try{
                ProtectedLogRecord.read(channel);
                try(ProtectedZipSource zip=new ProtectedZipSource(ProtectedLogRecord.zipSlice(channel))){if(!reportOnly(zip))return true;}
            }finally{if(channel.isOpen())channel.close();}
        }
        return false;
    }
    private static String embeddedDriver(LogExportFilter.Source zip)throws IOException {
        Set<String> values=new LinkedHashSet<>();
        for(LogExportFilter.Member member:zip.members()){
            if(member.directory()||!(member.name().equals("sys-info.html")||member.name().endsWith("/sys-info.html")))continue;
            if(member.size()<0||member.size()>32768)throw new IOException("Unsupported driver identity metadata");
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();
            try(InputStream in=member.open()){copy(in,bytes,32768);}
            Matcher match=DRIVER.matcher(new String(bytes.toByteArray(),StandardCharsets.UTF_8));
            while(match.find())values.add(match.group(1));
            // Explicit contradictory identifiers must never become absence and fall back
            // to a filename/previous driver, which could promote another person's day.
            if(values.size()>1)throw new IOException("Conflicting driver identifiers in source ZIP");
        }
        return values.isEmpty()?null:values.iterator().next();
    }
    ProtectedLogRecord metadata(String id)throws IOException,GeneralSecurityException{
        try(SeekableByteChannel channel=archive.open(id)){return ProtectedLogRecord.read(channel);}
    }
    Set<String> ids()throws IOException,GeneralSecurityException{return archive.ids();}
    Set<LocalDate> markedDates()throws IOException,GeneralSecurityException{return archive.markedDates();}
    synchronized Set<LocalDate> setMarked(LocalDate date,boolean marked)throws IOException,GeneralSecurityException{return archive.setMarked(date,marked);}
    InputStream openZip(String id)throws IOException,GeneralSecurityException{
        SeekableByteChannel channel=archive.open(id);
        try{ProtectedLogRecord.read(channel);return Channels.newInputStream(ProtectedLogRecord.zipSlice(channel));}
        catch(IOException|RuntimeException e){channel.close();throw e;}
    }
    synchronized void update(String id,ProtectedLogRecord replacement)throws IOException,GeneralSecurityException{
        try(InputStream zip=openZip(id)){archive.replace(id,out->{replacement.write(out);copy(zip,out,64L<<20);});}
    }
    synchronized void exportOrdinary(String id,OutputStream userDestination)throws IOException,GeneralSecurityException{exportOrdinary(id,userDestination,false);}
    synchronized void exportOrdinary(String id,OutputStream userDestination,boolean aggressive)throws IOException,GeneralSecurityException{
        // Verify complete encrypted input, then reapply date + mandatory privacy policy.
        SeekableByteChannel channel=archive.open(id);
        try{
            ProtectedLogRecord record=ProtectedLogRecord.read(channel);
            try(ProtectedZipSource zip=new ProtectedZipSource(ProtectedLogRecord.zipSlice(channel))){
                LogExportFilter.write(zip,userDestination,record.date,true);
            }
        }finally{if(channel.isOpen())channel.close();}
    }
    synchronized ProtectedLogRecord portableMetadata(ProtectedLogRecord record,String prepared)throws IOException,GeneralSecurityException{
        String digest=debugDigest(openPrepared(prepared));
        boolean reportOnly;
        try(ProtectedZipSource zip=new ProtectedZipSource(stage.open(prepared))){reportOnly=reportOnly(zip);}
        ProtectedLogRecord canonical=PortableDebugRecord.canonical(record,PortableDebugRecord.sourceReport(openPrepared(prepared),record,reportOnly),reportOnly);
        return PortableDebugRecord.exported(canonical,digest);
    }
    synchronized String prepareDiagnostic(String id)throws IOException,GeneralSecurityException{
        return stage.writeNew(out->{
            try(SeekableByteChannel channel=archive.open(id)){
                ProtectedLogRecord record=ProtectedLogRecord.read(channel);
                try(ProtectedZipSource zip=new ProtectedZipSource(ProtectedLogRecord.zipSlice(channel))){
                    LogExportFilter.writeRich(zip,out,record.date);
                }
            }
        });
    }
    synchronized String prepareOrdinary(String id)throws IOException,GeneralSecurityException {return prepareOrdinary(id,false);}
    synchronized String prepareOrdinary(String id,boolean aggressive)throws IOException,GeneralSecurityException {
        // Ciphertext staging stays outside backup and survives no cleartext cache file.
        return stage.writeNew(out->exportOrdinary(id,out,aggressive));
    }
    String prepare(ProtectedArchiveStore.Writer writer)throws IOException,GeneralSecurityException{return stage.writeNew(writer);}
    SeekableByteChannel openPreparedChannel(String id)throws IOException,GeneralSecurityException{return stage.open(id);}
    long zipSize(String id)throws IOException,GeneralSecurityException{try(SeekableByteChannel channel=archive.open(id)){ProtectedLogRecord.read(channel);return channel.size()-channel.position();}}
    InputStream openPrepared(String id)throws IOException,GeneralSecurityException{return Channels.newInputStream(stage.open(id));}
    void discardPrepared(String id)throws IOException{stage.discardTemporary(id);}
    static final class DebugImportResult{
        final int imported,duplicates,omittedAnnotations,marksAdded,enriched;
        DebugImportResult(int imported,int duplicates,int omittedAnnotations,int marksAdded,int enriched){this.imported=imported;this.duplicates=duplicates;this.omittedAnnotations=omittedAnnotations;this.marksAdded=marksAdded;this.enriched=enriched;}
    }
    /** Local-only cache provenance is never accepted from or exposed in an external Debug bundle. */
    static Map<String,byte[]> debugExportFields(ProtectedLogRecord record)throws IOException{
        Map<String,byte[]> fields=new LinkedHashMap<>(record.sidecars);
        byte[] times=fields.get("times"),derived=fields.get("times-derived");
        if(times!=null&&derived!=null&&!fields.containsKey("times.new")&&!fields.containsKey("times.bak")){
            try{
                if(MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(times),derived))fields.remove("times");
            }catch(NoSuchAlgorithmException e){throw new IOException(e);}
        }
        byte[] original=fields.get("original-report"),verified=fields.get("original-verified");
        // Do not discard a conflicting or historical original snapshot just because a new
        // source-derived report was computed. Only exact, locally verified state is derived.
        if(original!=null&&verified!=null&&MessageDigest.isEqual(original,verified))fields.remove("original-report");
        for(String key:new String[]{"debug-restored","migration-id","migration-origin","legacy.properties","times-derived","original-verified","privacy-policy","endpoint-labels"})fields.remove(key);
        return fields;
    }
    private static String generatedAnnotation(String text,LocalDate date){
        return text.equals(DailyReportBackup.description(date))?text:"";
    }
    // Legacy user annotations are opt-in, local data; they are never a portable format.
    static boolean validLocalDescription(String text){
        return text!=null&&text.length()<=LogArchive.DESCRIPTION_LIMIT&&!text.trim().isEmpty()&&
            text.codePoints().noneMatch(c->c!='\n'&&(Character.isISOControl(c)||Character.getType(c)==Character.FORMAT||
                Character.getType(c)==Character.SURROGATE||Character.getType(c)==Character.LINE_SEPARATOR||Character.getType(c)==Character.PARAGRAPH_SEPARATOR));
    }
    private static String legacyDescription(String text,LocalDate date,boolean restoreCustom){
        return DailyReportBackup.permittedDescription(text,date)||(restoreCustom&&validLocalDescription(text))?text:"";
    }
    private static String snapshotIdentity(ProtectedLogRecord record,String digest,boolean detailed,boolean restoreCustom)throws IOException{
        try{
            MessageDigest hash=MessageDigest.getInstance("SHA-256");
            Map<String,byte[]> sidecars=new TreeMap<>(StoredReportSchema.privacyFilteredSidecars(record.driver,record.date,debugExportFields(record)));
            for(String key:new String[]{"import-kind","retention-mode"})sidecars.remove(key);
            // A validated date description is part of a detailed legacy record's identity.
            // A previously stripped copy must not suppress a newly enriched import.
            String title=detailed?generatedAnnotation(record.title,record.date):"";
            String description=detailed?legacyDescription(record.description,record.date,restoreCustom):"";
            ProtectedLogRecord comparable=new ProtectedLogRecord(record.driver,record.date,record.captured,title,description,detailed?sidecars:Collections.emptyMap());
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();comparable.write(bytes);
            hash.update(bytes.toByteArray());hash.update(digest.getBytes(StandardCharsets.US_ASCII));
            return Base64.getEncoder().encodeToString(hash.digest());
        }catch(NoSuchAlgorithmException e){throw new IOException(e);}
    }
    // Only compare validated retained fields, not local derived caches or untrusted provenance.
    private static ProtectedLogRecord enrichmentCanonical(ProtectedLogRecord r,String[] report,boolean reportOnly,boolean restoreCustom)throws IOException{
        Map<String,byte[]> fields=debugExportFields(r);
        if(r.sidecars.containsKey("endpoint-labels"))fields.put("endpoint-labels",r.sidecars.get("endpoint-labels"));
        boolean custom=restoreCustom&&validLocalDescription(r.description)&&!DailyReportBackup.permittedDescription(r.description,r.date);
        ProtectedLogRecord canonical=PortableDebugRecord.canonical(new ProtectedLogRecord(r.driver,r.date,r.captured,r.title,custom?"":r.description,fields),report,reportOnly);
        // Reintroduce the local note solely for exact local identity comparisons.
        return custom?new ProtectedLogRecord(canonical.driver,canonical.date,canonical.captured,canonical.title,r.description,canonical.sidecars):canonical;
    }
    private static String enrichmentIdentity(ProtectedLogRecord canonical,String digest)throws IOException{
        return PortableDebugRecord.identity(new ProtectedLogRecord(canonical.driver,canonical.date,canonical.captured,"","",canonical.sidecars),digest);
    }
    private static boolean compatibleAnnotation(String local,String incoming){return local.isEmpty()||local.equals(incoming);}
    private static boolean contributesAnnotation(ProtectedLogRecord local,ProtectedLogRecord incoming){
        return compatibleAnnotation(local.title,incoming.title)&&compatibleAnnotation(local.description,incoming.description)&&
            ((local.title.isEmpty()&&!incoming.title.isEmpty())||(local.description.isEmpty()&&!incoming.description.isEmpty()));
    }
    private static String endpointIdentity(ProtectedLogRecord record)throws IOException{
        byte[] labels=record.sidecars.get("endpoint-labels");
        if(labels==null)return null;
        try{return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(labels));}
        catch(NoSuchAlgorithmException e){throw new IOException(e);}
    }
    private static String debugDigest(InputStream in)throws IOException,GeneralSecurityException{
        return PortableDebugRecord.zipDigest(in);
    }
    private static void validateDebugZip(ProtectedZipSource zip,ProtectedLogRecord record)throws IOException{
        String found=embeddedDriver(zip);if(found!=null&&!found.equals(record.driver))throw new IOException("Diagnostic ZIP driver mismatch");
        List<LogExportFilter.Member> members=zip.members();if(members.isEmpty())throw new IOException("Empty diagnostic ZIP");
        Set<String> names=new HashSet<>();long expanded=0;int files=0;
        for(LogExportFilter.Member m:members){
            String n=m.name();if(n.isEmpty()||n.startsWith("/")||n.contains("\\")||n.contains(":")||
                Arrays.asList(n.split("/")).contains("..")||!names.add(n))throw new IOException("Unsafe diagnostic ZIP member");
            if(m.directory())continue;files++;
            if(m.size()<0||m.size()>(128L<<20)||m.size()>(256L<<20)-expanded)throw new IOException("Diagnostic ZIP exceeds expanded limit");
            expanded+=m.size();
            try(InputStream in=m.open()){
                if(n.equals("cisExport-report.txt")){
                    if(m.size()>33000)throw new IOException("Diagnostic rendered report exceeds bounds");
                    ByteArrayOutputStream bytes=new ByteArrayOutputStream();
                    copy(in,bytes,m.size());
                    // The file is explicitly dated, unlike a historical multi-day source ZIP.
                    // Reject before committing any batch member, not at first report display.
                    FinishedReportSchema.validate(new String(bytes.toByteArray(),StandardCharsets.ISO_8859_1),record.date);
                }else copy(in,new OutputStream(){public void write(int b){}public void write(byte[] b,int off,int count){}},m.size());
            }
        }
        if(files==0)throw new IOException("Empty diagnostic ZIP");
    }
    synchronized DebugImportResult importDebugArchive(InputStream source)throws IOException,GeneralSecurityException{return importDebugArchive(source,false);}
    synchronized DebugImportResult importDebugArchive(InputStream source,boolean restoreCustom)throws IOException,GeneralSecurityException{
        Set<String> exact=new HashSet<>(),basic=new HashSet<>(),exactWithLabels=new HashSet<>(),basicWithLabels=new HashSet<>(),portableIdentities=new HashSet<>();
        Map<String,List<String>> enrichmentCandidates=new HashMap<>();Set<String> enrichmentIdentities=new HashSet<>();
        for(String id:archive.ids()){
            ProtectedLogRecord r=metadata(id);String normalized=prepareDiagnostic(id);String digest;
            try{
                digest=debugDigest(openPrepared(normalized));
                try{
                    boolean isReport;try(ProtectedZipSource zip=new ProtectedZipSource(stage.open(normalized))){isReport=reportOnly(zip);}
                    ProtectedLogRecord canonical=PortableDebugRecord.canonical(r,PortableDebugRecord.sourceReport(openPrepared(normalized),r,isReport),isReport);
                    portableIdentities.add(PortableDebugRecord.identity(canonical,digest));
                }catch(PortableDebugRecord.Unsupported unsupported){/* Existing unsupported local annotations are preserved, not considered identical. */}
                try{
                    boolean isReport;try(ProtectedZipSource zip=new ProtectedZipSource(stage.open(normalized))){isReport=reportOnly(zip);}
                    ProtectedLogRecord canonical=enrichmentCanonical(r,PortableDebugRecord.sourceReport(openPrepared(normalized),r,isReport),isReport,restoreCustom);
                    enrichmentIdentities.add(PortableDebugRecord.identity(canonical,digest));
                    if(r.title.isEmpty()||r.description.isEmpty())enrichmentCandidates.computeIfAbsent(enrichmentIdentity(canonical,digest),k->new ArrayList<>()).add(id);
                }catch(PortableDebugRecord.Unsupported unsupported){/* No inference from unvalidated local metadata. */}
            }finally{discardPrepared(normalized);}
            String full=snapshotIdentity(r,digest,true,restoreCustom),plain=snapshotIdentity(r,digest,false,restoreCustom);
            exact.add(full);basic.add(plain);
            String labels=endpointIdentity(r);
            if(labels!=null){exactWithLabels.add(full+"|"+labels);basicWithLabels.add(plain+"|"+labels);}
        }
        List<String> staged=new ArrayList<>();List<ProtectedArchiveStore.Writer> writers=new ArrayList<>();
        Map<String,ProtectedArchiveStore.Writer> replacements=new LinkedHashMap<>();
        Map<String,ProtectedLogRecord> pending=new HashMap<>();Set<LocalDate> incomingMarks=new TreeSet<>();int[] duplicates={0},omittedAnnotations={0};
        try{
            DebugArchiveImport.read(source,(member,input)->{
                if(member.calendarMarks){
                    if(!pending.isEmpty())throw new IOException("Calendar marks interrupt diagnostic record metadata");
                    incomingMarks.addAll(CalendarMarkTransfer.read(input));return;
                }
                if(member.metadata){
                    if(!pending.isEmpty())throw new IOException("Unpaired diagnostic metadata");
                    DataInputStream d=new DataInputStream(input);ProtectedLogRecord r=ProtectedLogRecord.readMetadata(d);
                    if(d.read()!=-1||pending.put(member.name,r)!=null)throw new IOException("Invalid diagnostic metadata");
                    member.check(r);return;
                }
                ProtectedLogRecord supplied=pending.remove(member.name);if(!pending.isEmpty())throw new IOException("Unpaired diagnostic metadata");boolean detailed=supplied!=null;
                ProtectedLogRecord original=detailed?supplied:member.fallback();
                StoredReportSchema.validateSidecars(original.driver,original.date,original.sidecars);
                boolean portable=PortableDebugRecord.portable(original);
                if(!portable&&(original.sidecars.containsKey("endpoint-labels")||original.sidecars.containsKey(PortableDebugRecord.LABEL_ORIGIN)))
                    throw new PortableDebugRecord.Unsupported();
                Map<String,byte[]> sidecars=StoredReportSchema.privacyFilteredSidecars(original.driver,original.date,original.sidecars);
                for(String key:new String[]{"migration-id","migration-origin","legacy.properties","original-verified","times-derived"})sidecars.remove(key);
                sidecars.put("debug-restored",new byte[]{1});sidecars.put("privacy-policy",privacyPolicy());
                String title=generatedAnnotation(original.title,original.date),description=legacyDescription(original.description,original.date,restoreCustom);
                if(!portable&&(!original.title.equals(title)||!original.description.equals(description)))omittedAnnotations[0]++;
                ProtectedLogRecord record=portable?original:new ProtectedLogRecord(original.driver,original.date,original.captured,title,description,sidecars);
                // Seal the complete record now. Each pending writer retains only an opaque
                // staging ID, not a metadata map (up to 128 KiB per member). No plaintext
                // metadata or ZIP is persisted outside the encrypted scratch store.
                String id=stage.writeNew(out->{record.write(out);copy(input,out,LogArchive.MAX_ZIP);});staged.add(id);
                try(SeekableByteChannel channel=stage.open(id)){
                    ProtectedLogRecord.read(channel);
                    try(ProtectedZipSource zip=new ProtectedZipSource(ProtectedLogRecord.zipSlice(channel))){validateDebugZip(zip,record);}
                }
                String sourceId=id;
                // Re-derive the two approved report labels from source evidence (not imported
                // report/sidecar text). A public Debug export contains no source labels,
                // so no missing information is reconstructed.
                Map<String,byte[]> cleanFields=new LinkedHashMap<>(record.sidecars);
                ProtectedLogRecord cleanedRecord;
                String portableIdentity=null,rawDigest=null;
                if(portable){
                    boolean isReport;
                    try(SeekableByteChannel channel=stage.open(sourceId)){ProtectedLogRecord.read(channel);try(ProtectedZipSource zip=new ProtectedZipSource(ProtectedLogRecord.zipSlice(channel))){isReport=reportOnly(zip);}}
                    String[] report;
                    try(SeekableByteChannel channel=stage.open(sourceId)){ProtectedLogRecord.read(channel);report=PortableDebugRecord.sourceReport(Channels.newInputStream(ProtectedLogRecord.zipSlice(channel)),record,isReport);}
                    try(SeekableByteChannel channel=stage.open(sourceId)){ProtectedLogRecord.read(channel);rawDigest=debugDigest(Channels.newInputStream(ProtectedLogRecord.zipSlice(channel)));}
                    ProtectedLogRecord canonical=PortableDebugRecord.canonical(record,report,isReport);
                    PortableDebugRecord.verify(record,canonical,rawDigest);
                    portableIdentity=PortableDebugRecord.identity(canonical,rawDigest);
                    cleanedRecord=PortableDebugRecord.restored(canonical);
                    // Portable metadata describes retained history, not authenticated
                    // local import activity. Keep it on the record, never promote the
                    // device's live repeat-import catalogue from an external archive.
                }else{
                try(SeekableByteChannel channel=stage.open(sourceId)){
                    ProtectedLogRecord.read(channel);
                    try(InputStream rawForLabels=Channels.newInputStream(ProtectedLogRecord.zipSlice(channel))){
                        byte[] labels=local.couriertimes.cislogs.report.EndpointLabels.capture(rawForLabels,record.date);
                        if(labels!=null)cleanFields.put("endpoint-labels",labels);
                    }
                }
                cleanedRecord=new ProtectedLogRecord(record.driver,record.date,record.captured,record.title,record.description,cleanFields);
                }
                String cleaned=stage.writeNew(out->{
                    cleanedRecord.write(out);
                    try(SeekableByteChannel channel=stage.open(sourceId)){
                        ProtectedLogRecord.read(channel);
                        try(ProtectedZipSource zip=new ProtectedZipSource(ProtectedLogRecord.zipSlice(channel))){
                            LogExportFilter.writeRich(zip,zipBound(out),record.date);
                        }
                    }
                });
                staged.add(cleaned);stage.discardTemporary(sourceId);staged.remove(sourceId);
                String digest;
                try(SeekableByteChannel channel=stage.open(cleaned)){
                    ProtectedLogRecord.read(channel);
                    digest=debugDigest(Channels.newInputStream(ProtectedLogRecord.zipSlice(channel)));
                }
                if(portable&&!digest.equals(rawDigest))throw new PortableDebugRecord.Unsupported();
                String full=snapshotIdentity(cleanedRecord,digest,true,restoreCustom),plain=snapshotIdentity(cleanedRecord,digest,false,restoreCustom);
                String labels=endpointIdentity(cleanedRecord);
                boolean duplicate=portable?portableIdentities.contains(portableIdentity):labels==null?(detailed?exact.contains(full):basic.contains(plain))
                    :(detailed?exactWithLabels.contains(full+"|"+labels):basicWithLabels.contains(plain+"|"+labels));
                if(duplicate){duplicates[0]++;stage.discardTemporary(cleaned);staged.remove(cleaned);return;}
                // A uniquely matching old blank entry can receive only the validated
                // annotation; keep its logical identity, original ZIP and all local metadata.
                if(!cleanedRecord.title.isEmpty()||!cleanedRecord.description.isEmpty())try{
                    boolean isReport;String[] sourceReport;
                    try(SeekableByteChannel ch=stage.open(cleaned)){ProtectedLogRecord.read(ch);try(ProtectedZipSource zip=new ProtectedZipSource(ProtectedLogRecord.zipSlice(ch))){isReport=reportOnly(zip);}}
                    try(SeekableByteChannel ch=stage.open(cleaned)){ProtectedLogRecord.read(ch);sourceReport=PortableDebugRecord.sourceReport(Channels.newInputStream(ProtectedLogRecord.zipSlice(ch)),cleanedRecord,isReport);}
                    ProtectedLogRecord canonical=enrichmentCanonical(cleanedRecord,sourceReport,isReport,restoreCustom&&!portable);
                    String validatedIdentity=PortableDebugRecord.identity(canonical,digest);
                    if(enrichmentIdentities.contains(validatedIdentity)){duplicates[0]++;stage.discardTemporary(cleaned);staged.remove(cleaned);return;}
                    List<String> candidates=enrichmentCandidates.getOrDefault(enrichmentIdentity(canonical,digest),Collections.emptyList());
                    String target=null;ProtectedLogRecord old=null;int matches=0;
                    for(String candidate:candidates){
                        ProtectedLogRecord local=metadata(candidate);
                        if(!replacements.containsKey(candidate)&&contributesAnnotation(local,cleanedRecord)){target=candidate;old=local;matches++;}
                    }
                    if(matches==1){
                        final String stableId=target;
                        ProtectedLogRecord replacement=new ProtectedLogRecord(old.driver,old.date,old.captured,
                            old.title.isEmpty()?cleanedRecord.title:old.title,old.description.isEmpty()?cleanedRecord.description:old.description,old.sidecars);
                        String stagedReplacement=stage.writeNew(out->{replacement.write(out);try(InputStream zip=openZip(stableId)){copy(zip,out,LogArchive.MAX_ZIP);}});
                        staged.add(stagedReplacement);
                        replacements.put(stableId,out->{try(InputStream in=Channels.newInputStream(stage.open(stagedReplacement))){copy(in,out,ProtectedArchiveStore.MAX_RECORD);}});
                        enrichmentIdentities.add(validatedIdentity);
                        exact.add(full);basic.add(plain);if(portable)portableIdentities.add(portableIdentity);
                        if(labels!=null){exactWithLabels.add(full+"|"+labels);basicWithLabels.add(plain+"|"+labels);}
                        stage.discardTemporary(cleaned);staged.remove(cleaned);return;
                    }
                }catch(PortableDebugRecord.Unsupported unsupported){/* Retain a distinct validated import rather than infer identity. */}
                // Label-enriched source evidence is a distinct record; never overwrite
                // an earlier privacy-filtered copy. Label-free Debug transfers still
                // deduplicate against an existing record with the same safe payload.
                exact.add(full);basic.add(plain);
                if(portable)portableIdentities.add(portableIdentity);
                if(labels!=null){exactWithLabels.add(full+"|"+labels);basicWithLabels.add(plain+"|"+labels);}
                writers.add(out->{try(InputStream in=Channels.newInputStream(stage.open(cleaned))){copy(in,out,ProtectedArchiveStore.MAX_RECORD);}});
            });
            if(!pending.isEmpty())throw new IOException("Unpaired diagnostic metadata");
            int marksAdded=archive.writeBatch(writers,incomingMarks,replacements);
            return new DebugImportResult(writers.size(),duplicates[0],omittedAnnotations[0],marksAdded,replacements.size());
        }finally{for(String id:staged)try{stage.discardTemporary(id);}catch(IOException ignored){/* Ciphertext-only scratch; do not misreport a committed import. */}}
    }
    synchronized void delete(String id)throws IOException,GeneralSecurityException{archive.delete(id);}
    synchronized void deleteAll(Collection<String> ids)throws IOException,GeneralSecurityException{archive.deleteAll(ids);}
    synchronized boolean clearData()throws IOException,GeneralSecurityException{
        boolean records=archive.clearData();
        boolean scratch=stage.clearAuthenticatedRecords();
        boolean pending=stage.stagingEmpty();
        return records&&scratch&&pending;
    }

    private static OutputStream zipBound(OutputStream out){
        return new OutputStream(){
            long used=0;
            public void write(int b)throws IOException{if(used==(64L<<20))throw new IOException("ZIP size limit");out.write(b);used++;}
            public void write(byte[] b,int off,int n)throws IOException{if(n<0||n>(64L<<20)-used)throw new IOException("ZIP size limit");out.write(b,off,n);used+=n;}
            public void flush()throws IOException{out.flush();}
            public void close()throws IOException{flush();}
        };
    }
    private static void copy(InputStream in,OutputStream out,long limit)throws IOException{
        byte[] b=new byte[32768];long total=0;
        try{for(int n;(n=in.read(b))!=-1;){if(n==0||n>limit-total)throw new IOException("Archive size limit");out.write(b,0,n);total+=n;}}
        finally{Arrays.fill(b,(byte)0);}
    }
}
