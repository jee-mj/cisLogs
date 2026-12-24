// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.zip.ZipInputStream;
import local.couriertimes.cislogs.report.Draft;
import local.couriertimes.cislogs.report.Extractor;
import local.couriertimes.cislogs.report.EndpointLabels;

/** Portable diagnostic data is typed, not authenticated by its sender. */
final class PortableDebugRecord {
    static final String TRANSFER="portable-transfer", LABEL_ORIGIN="endpoint-label-origin";
    private static final String PREFIX="portable-v1:";
    private PortableDebugRecord(){}
    static boolean portable(ProtectedLogRecord r){return r.sidecars.containsKey(TRANSFER);}
    static class Unsupported extends IOException {
        Unsupported(){super("Portable archive contains unsupported or inconsistent retained metadata");}
    }
    static final class UnsupportedDescription extends Unsupported {}
    private static void require(boolean ok)throws IOException{if(!ok)throw new Unsupported();}
    private static String safeTitle(String text,ProtectedLogRecord r)throws IOException{
        // Arbitrary user prose cannot be proven free of third-party personal information.
        if(!text.isEmpty()&&!text.equals(DailyReportBackup.description(r.date)))throw new UnsupportedDescription();
        return text;
    }
    private static String safeDescription(String text,ProtectedLogRecord r)throws IOException{
        if(!DailyReportBackup.permittedDescription(text,r.date))throw new UnsupportedDescription();
        return text;
    }
    static String[] sourceReport(InputStream source,ProtectedLogRecord r,boolean reportOnly)throws IOException{
        try(InputStream in=source){
            if(reportOnly){
                try(ZipInputStream zip=new ZipInputStream(in)){
                    require(zip.getNextEntry()!=null);
                    ByteArrayOutputStream out=new ByteArrayOutputStream();
                    byte[] chunk=new byte[4096];
                    for(int n;(n=zip.read(chunk))!=-1;){require(out.size()+n<=33000);out.write(chunk,0,n);}
                    require(zip.getNextEntry()==null);
                    return TimeCorrections.values(FinishedReportSchema.withoutPrivateSuffixes(out.toString("UTF-8"),r.date));
                }
            }
            Draft d=Extractor.INSTANCE.read(in,r.date,()->false);
            require(!d.getDriverConflict()&&(d.getDriver()==null||d.getDriver().equals(r.driver)));
            return new String[]{known(d.getLogin()),known(d.getArrival()),known(d.getDelivery()),known(d.getLogoff())};
        }catch(Exception failure){throw new Unsupported();}
    }
    private static String known(String v){return v==null?"UNKNOWN":v;}
    private static String withoutLabel(String s){int i=s.indexOf(' ');return i<0?s:s.substring(0,i);}
    static ProtectedLogRecord canonical(ProtectedLogRecord r,String[] original,boolean reportOnly)throws IOException{
        Map<String,byte[]> safe=new TreeMap<>();
        for(String k:r.sidecars.keySet()){
            // Partial transaction remnants are not interchangeable application memory.
            require(!k.endsWith(".new")&&!k.endsWith(".bak"));
        }
        for(String k:new String[]{"times","original-report","original-verified"}){
            byte[] data=r.sidecars.get(k);if(data==null)continue;
            StoredReportSchema.Cache c=StoredReportSchema.cache(data,r.driver,r.date,!k.equals("times"));
            String[] rendered=TimeCorrections.values(c.text);
            for(int i=0;i<4;i++)require(withoutLabel(rendered[i]).equals(original[i]));
            // Caches are reproducible, not evidence. Finished-rendering-only sidecars
            // can carry extra user content; reject if that cannot be represented safely.
            String stripped=FinishedReportSchema.withoutPrivateSuffixes(c.text,r.date);
            require(c.text.equals(stripped));
            if(k.equals("times"))require(c.finished==reportOnly);
        }
        byte[] labels=r.sidecars.get("endpoint-labels");
        if(labels!=null){
            String literal=StoredReportSchema.utf8(labels);
            List<kotlin.Pair<String,String>> parsed=EndpointLabels.read(labels);
            require(parsed.size()==2);
            StringBuilder rebuilt=new StringBuilder();boolean present=false;
            for(int i=0;i<2;i++){
                kotlin.Pair<String,String> label=parsed.get(i);
                if(label!=null){
                    require(label.getFirst().equals(original[i+1])&&EndpointLabels.validAnnotation(label.getSecond()));
                    rebuilt.append(label.getFirst()).append('\t').append(label.getSecond());present=true;
                }
                rebuilt.append('\n');
            }
            require(present&&literal.equals(rebuilt.toString())&&Arrays.equals(labels,rebuilt.toString().getBytes(StandardCharsets.UTF_8)));
            safe.put("endpoint-labels",labels);
        }
        byte[] corrections=r.sidecars.get("corrections");
        if(corrections!=null){
            String[] vals=StoredReportSchema.corrections(corrections);
            for(int i=1;i<=2;i++){
                int sep=vals[i].indexOf(' ');
                if(sep>=0)require(!vals[i].startsWith("UNKNOWN ")&&EndpointLabels.validAnnotation(vals[i].substring(sep+1)));
            }
            safe.put("corrections",(String.join("\n",vals)+"\n").getBytes(StandardCharsets.UTF_8));
        }
        byte[] odo=r.sidecars.get("odometer");
        if(odo!=null)safe.put("odometer",StoredReportSchema.odometer(odo).getBytes(StandardCharsets.US_ASCII));
        for(String k:new String[]{"import-kind","retention-mode"}){
            byte[] b=r.sidecars.get(k);if(b==null)continue;
            String v=StoredReportSchema.utf8(b);
            if(k.equals("import-kind"))require(v.equals(reportOnly?"report":"source"));
            else require(Arrays.asList("full","aggressive","baseline").contains(v)&&(!reportOnly||!v.equals("full")));
            safe.put(k,b);
        }
        return new ProtectedLogRecord(r.driver,r.date,r.captured,safeTitle(r.title,r),safeDescription(r.description,r),safe);
    }
    // Ordered names and uncompressed contents, independent of compression implementation.
    // Container metadata is not retained application data and is rebuilt on import.
    static String zipDigest(InputStream input)throws IOException{
        try(ZipInputStream zip=new ZipInputStream(input)){
            MessageDigest archive=MessageDigest.getInstance("SHA-256");
            Set<String> names=new HashSet<>();long expanded=0;int count=0;
            for(java.util.zip.ZipEntry e;(e=zip.getNextEntry())!=null;){
                require(!e.isDirectory()&&names.add(e.getName())&&++count<=4096);
                byte[] name=e.getName().getBytes(StandardCharsets.UTF_8);
                require(name.length>0&&name.length<=4096);
                archive.update(java.nio.ByteBuffer.allocate(4).putInt(name.length).array());archive.update(name);
                MessageDigest member=MessageDigest.getInstance("SHA-256");
                byte[] buf=new byte[8192];long size=0;
                for(int n;(n=zip.read(buf))!=-1;){
                    size+=n;expanded+=n;require(size<=(16L<<20)&&expanded<=(128L<<20));member.update(buf,0,n);
                }
                archive.update(java.nio.ByteBuffer.allocate(8).putLong(size).array());archive.update(member.digest());
            }
            require(count>0);archive.update(java.nio.ByteBuffer.allocate(4).putInt(count).array());
            return Base64.getEncoder().encodeToString(archive.digest());
        }catch(NoSuchAlgorithmException e){throw new IOException(e);}
    }
    static String identity(ProtectedLogRecord canonical,String zipDigest)throws IOException{
        try{
            MessageDigest h=MessageDigest.getInstance("SHA-256");
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();canonical.write(bytes);
            h.update(bytes.toByteArray());h.update(zipDigest.getBytes(StandardCharsets.US_ASCII));
            return PREFIX+Base64.getEncoder().encodeToString(h.digest());
        }catch(NoSuchAlgorithmException e){throw new IOException(e);}
    }
    static ProtectedLogRecord exported(ProtectedLogRecord canonical,String digest)throws IOException{
        Map<String,byte[]> f=new TreeMap<>(canonical.sidecars);
        f.put(TRANSFER,identity(canonical,digest).getBytes(StandardCharsets.US_ASCII));
        return new ProtectedLogRecord(canonical.driver,canonical.date,canonical.captured,canonical.title,canonical.description,f);
    }
    static void verify(ProtectedLogRecord supplied,ProtectedLogRecord canonical,String digest)throws IOException{
        ProtectedLogRecord expected=exported(canonical,digest);
        require(supplied.title.equals(expected.title)&&supplied.description.equals(expected.description)&&supplied.sidecars.keySet().equals(expected.sidecars.keySet()));
        for(String k:expected.sidecars.keySet())require(Arrays.equals(supplied.sidecars.get(k),expected.sidecars.get(k)));
    }
    static ProtectedLogRecord restored(ProtectedLogRecord canonical)throws IOException{
        Map<String,byte[]> f=new TreeMap<>(canonical.sidecars);
        f.put("debug-restored",new byte[]{1});f.put("privacy-policy",ProtectedLogRepository.privacyPolicy());
        boolean annotation=f.containsKey("endpoint-labels");
        if(f.containsKey("corrections"))for(String v:StoredReportSchema.corrections(f.get("corrections")))if(v.indexOf(' ')>=0)annotation=true;
        if(annotation)f.put(LABEL_ORIGIN,"portable-unverified".getBytes(StandardCharsets.US_ASCII));
        return new ProtectedLogRecord(canonical.driver,canonical.date,canonical.captured,canonical.title,canonical.description,f);
    }
}
