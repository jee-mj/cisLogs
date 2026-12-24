// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import java.io.*;
import java.time.LocalDate;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;
import java.util.zip.*;

final class LogExportFilter {
    private static final int MAX_TEXT=16<<20;
    private static final long MAX_EXPANDED=128L<<20;
    private static final Pattern RECORD=Pattern.compile("(?m)^\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d+: ");
    private static final Pattern MESSAGE_ENVELOPE=Pattern.compile(
        "(?im)(?:^|: )Processing Message => (?:M|Base|Query|Inquiry|Enquiry)\\h*$"
        +"|(?m)^.*?\\bMsgType=M\\h*$"
        +"|(?im)(?:^|: )(?:MsgCat|MsgCategory|MsgSource|Source|Sender|MsgOwner|MsgType)\\h*="
        +"\\h*(?:Base|Query|Inquiry|Enquiry)(?:\\h*\\[[^\\r\\n]*?\\])?\\h*$"
        +"|(?im)(?:^|: )MsgCat\\h*=\\h*[QBI]\\h*$"
        +"|(?im)^(?:\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d+: )?\\h*\\[(?:Base|Query|Inquiry|Enquiry)\\]"
        +"|(?im)^(?:\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d+: )?\\h*(?:Base|Query|Inquiry|Enquiry)\\h*:");
    private static final Pattern MESSAGE_BODY=Pattern.compile("(?im)^(?:\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d+: )?Msg=");
    private static final Pattern ACTION_FIELD=Pattern.compile("\\b([A-Za-z]+)=");
    private static final Pattern FIELD_START=Pattern.compile("^\\h*(?:Sending: |Receiving: |Received: )?[A-Za-z]+=");
    // Known wire envelopes: retain only canonical assignment and parser's sending provenance.
    // Host URL and protocol counters are never stored.
    private static final Pattern WIRE_FIELD=Pattern.compile(
        "^(?:Sending: String [0-9]{1,5} https?://[^\\s]+ [0-9]{1,5} |got next mesg: )(MsgType=[A-Za-z]+)\\h*$");
    private static final Pattern LOGOFF_RESPONSE=Pattern.compile(
        "Msg=OK [A-Za-z0-9_-]{1,16} Log Off\\. Thank you\\.");
    private static boolean logoffResponse(String[] lines){
        // Exact response schema; an arbitrary message or a multiline continuation
        // never grants authority to subsequent apparent assignments.
        List<String> fields=new ArrayList<>();
        for(String line:lines)if(!line.isBlank())fields.add(line);
        return fields.size()==6
            &&fields.get(0).matches("Date=[0-9]{4}-[0-9]{2}-[0-9]{2}")
            &&LOGOFF_RESPONSE.matcher(fields.get(1)).matches()
            &&fields.get(2).equals("MsgType=Logoff")
            &&fields.get(3).matches("Status=OK|Status=SOK")
            &&fields.get(4).matches("Time=[0-9]{2}:[0-9]{2}:[0-9]{2}")
            &&fields.get(5).matches("UID=[0-9]{1,8}");
    }

    private static final Set<String> ACTION_TYPES=new HashSet<>(Arrays.asList("arrive","p","d","logoff","a","j","c"));
    // Same fields consumed by Extractor; case-insensitive compatibility reader also detects conflicts.
    static final Set<String> REPORT_KEYS=new HashSet<>(Arrays.asList("sanitizationconflict","msgtype","date","time","jobid","legid","frlegid","tolegid","frcoy","frloc","tocoy","toloc","status","timepu","timedel","frarrtime","toarrtime","arrivedate","arrivetime"));
    private static final Set<String> HUMAN_TYPES=new HashSet<>(Arrays.asList("m","base","query","inquiry","enquiry"));
    private LogExportFilter() {}

    static String filterText(String name,String text) throws IOException { return filterText(name,text,false); }
    static String filterText(String name,String text,boolean aggressive) throws IOException {
        return filterText(name,text,aggressive,new LinkedHashMap<>());
    }
    private static String filterText(String name,String text,boolean aggressive,Map<String,String> sites) throws IOException {
        // Rendered reports and sys-info have their own explicit format and date-scope validation.
        String path=name.toLowerCase(Locale.ROOT);
        if(path.endsWith("sys-info.html") || name.equals("cisExport-report.txt"))return text;
        Matcher starts=RECORD.matcher(text);
        StringBuilder result=new StringBuilder(text.length());
        int begin=0;
        while(starts.find()) {
            int end=starts.start();
            if(end>begin) append(result,text.substring(begin,end),name,aggressive,sites);
            begin=end;
        }
        append(result,text.substring(begin),name,aggressive,sites);
        return result.toString();
    }

    private static String firstKey(String line) {
        // Match only the first key in the first 200 characters, just as the report parser does.
        Matcher m=ACTION_FIELD.matcher(line.substring(0,Math.min(200,line.length())));
        return m.find()?m.group(1).toLowerCase(Locale.ROOT):"";
    }
    private static String fieldValue(String line) {
        Matcher m=ACTION_FIELD.matcher(line.substring(0,Math.min(200,line.length())));
        return m.find()?line.substring(m.end()).trim():"";
    }
    private static final Set<String> TRACE_KEYS=new HashSet<>(REPORT_KEYS);
    static { TRACE_KEYS.add("jobno"); TRACE_KEYS.add("legno"); }
    private static final Set<String> KNOWN_DIAGNOSTICS=new HashSet<>(Arrays.asList(
        "loop start","loop started","send loop start","send loop started","send loop end",
        "run","timeout","connection timeout","connection lost","reconnecting","connected","disconnected","message withheld","unsupported json withheld","unrecognised content withheld"));
    private static final Pattern PICKUP=Pattern.compile("com\\.sicab\\.cisdriver3\\.activity\\.JobPickupActivity - loadData\\(\\) \\(jobId: [0-9]{1,10}, lineNo: 1\\)");
    private static final Set<String> RICH_LEG_KEYS=new HashSet<>(Arrays.asList("items","toitems","weight","toweight","cub","serv","toserv"));
    /** Preserve equality/conflict relationships without retaining unsupported private values. */
    private static String opaque(Map<String,String> values,String kind,String raw){
        if(raw.length()>160)return null;
        String key=kind+":"+raw;
        String prior=values.get(key);if(prior!=null)return prior;
        if(values.size()>=10000)return null;
        String label=kind+"-"+(values.size()+1);values.put(key,label);return label;
    }
    private static String safeValue(String key,String value,Map<String,String> sites,boolean aggressive){
        if(!aggressive&&RICH_LEG_KEYS.contains(key)){
            if(key.equals("serv")||key.equals("toserv"))return value.matches("[12]V")?value:null;
            if(key.equals("items")||key.equals("toitems"))return value.matches("[0-9]{1,4}")?value:null;
            return value.matches("[0-9]{1,6}(?:\\.[0-9]{1,3})?")?value:null;
        }
        if(value.isEmpty())return "";
        if(!TRACE_KEYS.contains(key))return null;
        if(Arrays.asList("frcoy","frloc","tocoy","toloc").contains(key)){
            // Opaque per-archive equality labels; no original customer names or addresses.
            return opaque(sites,"SITE",value);
        }
        if(key.equals("msgtype"))return ACTION_TYPES.contains(value.toLowerCase(Locale.ROOT))?value:null;
        if(key.equals("status"))return value.matches("OK|SOK|ERR|ERROR|FAIL|FAILED|[0-9]{1,4}")?value:opaque(sites,"STATUS",value);
        if(key.equals("sanitizationconflict"))return value.equals("1")?"1":null;
        if(key.equals("jobno"))return value.matches("[0-9]{1,16}|[A-Za-z]{1,8}[0-9]{1,12}")?value:null;
        if(key.endsWith("id")||key.equals("legno"))return value.matches("[0-9]{1,10}")?value:opaque(sites,key.equals("jobid")?"JOBREF":"LEGREF",value);
        if(key.equals("date"))return value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")?value:null;
        if(key.equals("arrivedate"))return value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")?value:opaque(sites,"INVALID-DATE",value);
        if(key.equals("time"))return value.matches("[0-9]{2}:[0-9]{2}:[0-9]{2}")?value:null;
        if(key.equals("arrivetime"))return value.matches("[0-9]{2}:[0-9]{2}:[0-9]{2}")?value:opaque(sites,"INVALID-TIME",value);
        if(Arrays.asList("timepu","timedel","frarrtime","toarrtime").contains(key)){
            if(value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}"))return value;
            return opaque(sites,"INVALID-SNAPSHOT",value);
        }
        return null;
    }
    private static void append(StringBuilder out,String record,String name,boolean aggressive,Map<String,String> sites)throws IOException {
        Matcher h=RECORD.matcher(record);if(!h.lookingAt())return;
        String body=record.substring(h.end());
        if(body.trim().startsWith("{")){appendJson(out,record,h.end(),body,sites,aggressive);return;}
        if((name.equals("debug/log.txt")||name.equals("debug/log.back.txt"))&&PICKUP.matcher(body.trim()).matches()){
            out.append(record,0,h.end()).append(body.trim()).append('\n');return;
        }
        String[] lines=body.split("\\R",-1);
        boolean safeLogoff=logoffResponse(lines);
        // Normalize only exact known wire envelopes, never arbitrary embedded fields.
        // Only frame-leading transport headers have this meaning. Match the same
        // first assignment and 200-character window as Extractor, so a URL query
        // assignment or oversized envelope cannot create a new lexical event.
        if(lines.length>0){
            Matcher wire=WIRE_FIELD.matcher(lines[0]);
            Matcher first=ACTION_FIELD.matcher(lines[0].substring(0,Math.min(200,lines[0].length())));
            if(wire.matches()&&first.find()&&first.group(1).equals("MsgType")&&first.start()==wire.start(1))
                lines[0]=wire.group(1);
        }
        boolean operational=false,human=false,conflict=false;
        for(String line:lines){
            if(firstKey(line).equals("msg")&&!safeLogoff)human=true;
            if(firstKey(line).equals("msgtype")){
                String type=fieldValue(line).toLowerCase(Locale.ROOT);
                operational|=ACTION_TYPES.contains(type);human|=HUMAN_TYPES.contains(type);
            }
        }
        human|=MESSAGE_ENVELOPE.matcher(record).find()||(!safeLogoff&&MESSAGE_BODY.matcher(record).find());
        if(human&&!operational){if(!aggressive)out.append(record,0,h.end()).append("Diagnostic: message withheld\n");return;}
        StringBuilder kept=new StringBuilder();boolean removing=false;
        for(String line:lines){
            String key=firstKey(line);
            if(!TRACE_KEYS.contains(key)&&(aggressive||!RICH_LEG_KEYS.contains(key))){if(!key.isEmpty())removing=true;continue;}
            if(!FIELD_START.matcher(line).find()){conflict=true;continue;}
            if(removing&&human){conflict=true;continue;}
            Matcher m=ACTION_FIELD.matcher(line);
            if(!m.find())continue;
            String value=safeValue(key,fieldValue(line),sites,aggressive);
            if(value==null){if(REPORT_KEYS.contains(key))conflict=true;continue;}
            // Keep source prefix, exact lexical key/case and duplicates so conflict never becomes certainty.
            if(kept.length()==0&&body.startsWith("Sending: "))kept.append("Sending: ");
            kept.append(m.group(1)).append('=').append(value).append('\n');removing=false;
        }
        if(kept.length()>0){
            if(conflict&&!kept.toString().contains("SanitizationConflict=1"))kept.append("SanitizationConflict=1\n");
            out.append(record,0,h.end()).append(kept);
        }else if(!aggressive){
            String label=body.trim().toLowerCase(Locale.ROOT);
            if(label.startsWith("diagnostic: "))label=label.substring("diagnostic: ".length());
            out.append(record,0,h.end()).append("Diagnostic: ").append(KNOWN_DIAGNOSTICS.contains(label)?label:"unrecognised content withheld").append('\n');
        }
    }
    private static void appendJson(StringBuilder out,String record,int header,String body,Map<String,String> sites,boolean aggressive)throws IOException{
        List<LogRecordJson.Field> fields;
        try{fields=LogRecordJson.parse(body);}catch(IOException invalid){
            throw new IOException("Unsupported diagnostic JSON record");
        }
        boolean human=false,operational=false,conflict=false;
        for(LogRecordJson.Field field:fields){
            String key=field.key.toLowerCase(Locale.ROOT),value=field.value.trim().toLowerCase(Locale.ROOT);
            if(key.equals("msgtype")){human|=HUMAN_TYPES.contains(value);operational|=ACTION_TYPES.contains(value);}
            if(key.equals("msg"))human=true;
        }
        if(human&&!operational){if(!aggressive)out.append(record,0,header).append("Diagnostic: message withheld\n");return;}
        List<LogRecordJson.Field> kept=new ArrayList<>();
        for(LogRecordJson.Field field:fields){
            String key=field.key.toLowerCase(Locale.ROOT);
            if(!TRACE_KEYS.contains(key)&&(aggressive||!RICH_LEG_KEYS.contains(key)))continue;
            String value=safeValue(key,field.value.trim(),sites,aggressive);
            if(value==null){if(REPORT_KEYS.contains(key))conflict=true;continue;}
            // All allowed values are bounded lexical tokens; emit JSON, never promote to text.
            kept.add(new LogRecordJson.Field(field.key,value,"\""+field.key+"\"","\""+value+"\""));
        }
        if(!kept.isEmpty())out.append(record,0,header).append(LogRecordJson.render(kept,conflict||human&&operational));
    }
    static void write(File source,OutputStream output,LocalDate date) throws IOException {
        write(source,output,date,false);
    }
    static void writeScoped(File source,OutputStream output,LocalDate date) throws IOException {
        writeScoped(source,output,date,true);
    }
    static void writeScoped(File source,OutputStream output,LocalDate date,boolean aggressive) throws IOException {
        write(source,output,date,aggressive);
    }
    // Archive reader abstraction for seekable ZIPs.
    interface Member {
        String name(); boolean directory(); long size();
        InputStream open() throws IOException;
    }
    interface Source extends AutoCloseable {
        List<Member> members() throws IOException;
        @Override void close() throws IOException;
    }
    static Source fileSource(File source)throws IOException {
        ZipFile zip=new ZipFile(source);
        return new Source(){
            public List<Member> members()throws IOException{
                if(zip.size()==0||zip.size()>4096)throw new IOException("Unsupported ZIP member count");
                List<Member> out=new ArrayList<>();
                Enumeration<? extends ZipEntry> list=zip.entries();
                while(list.hasMoreElements()){
                    ZipEntry e=list.nextElement();
                    out.add(new Member(){
                        public String name(){return e.getName();}
                        public boolean directory(){return e.isDirectory();}
                        public long size(){return e.getSize();}
                        public InputStream open()throws IOException{return zip.getInputStream(e);}
                    });
                }
                return out;
            }
            public void close()throws IOException{zip.close();}
        };
    }
    private static void write(File source,OutputStream output,LocalDate date,boolean aggressive) throws IOException {
        try(Source zip=fileSource(source)){write(zip,output,date,aggressive);}
    }
    static void writeRich(Source zip,OutputStream output,LocalDate date)throws IOException{write(zip,output,date,false);}
    static void write(Source zip,OutputStream output,LocalDate date,boolean aggressive) throws IOException {
        List<Member> members=zip.members();
        if(members.isEmpty()||members.size()>4096)throw new IOException("Unsupported ZIP member count");
        Set<String> names=new HashSet<>();
        LogDayScope scope=new LogDayScope(date);
        Map<String,String> sites=new LinkedHashMap<>();
        long[] total={0};int fileCount=0,reportCount=0;
        for(Member member:members) {
            String name=member.name(), lower=name.toLowerCase(Locale.ROOT);
            if(name.isEmpty() || name.startsWith("/") || name.indexOf('\\')>=0 || name.indexOf(':')>=0 ||
               Arrays.asList(name.split("/")).contains("..") || !names.add(name))
                throw new IOException("Unsupported ZIP member name");
            if(member.directory())continue;
            fileCount++;if(name.equals("cisExport-report.txt"))reportCount++;
            if(!lower.endsWith(".txt") && !lower.endsWith(".log") && !lower.endsWith(".html"))
                throw new IOException("Unrecognised log format; refusing unfiltered export");
            scope.inspect(name,read(member,total,aggressive,sites));
        }
        if(reportCount>0&&(fileCount!=1||reportCount!=1))throw new IOException("Rendered reports must occupy their own archive");
        total[0]=0;Set<String> outputNames=new HashSet<>();int ordinal=0;
        // Canonicalize opaque equality IDs only after date scoping. Earlier discarded
        // observations must not influence the stable IDs of retained records.
        Map<String,String> retainedSites=new LinkedHashMap<>();
        try(ZipOutputStream clean=new ZipOutputStream(output)){
            for(Member member:members) {
                if(member.directory())continue; // folder names can contain unrelated historical metadata
                String canonical=canonicalName(member.name(),++ordinal);
                // Never canonicalize an unfamiliar debug path to debug/log.txt; that would invent pickup provenance.
                if(!outputNames.add(canonical))throw new IOException("Duplicate canonical ZIP member");
                ZipEntry safe=new ZipEntry(canonical);
                safe.setTime(315532800000L);
                clean.putNextEntry(safe);
                String retained=scope.retain(member.name(),read(member,total,aggressive,sites));
                clean.write(filterText(member.name(),retained,aggressive,retainedSites).getBytes(StandardCharsets.ISO_8859_1));
                clean.closeEntry();
            }
        }
    }
    private static final Pattern KNOWN_MEMBER=Pattern.compile("(?:app|service|io|thread|comm|net|debug|msgProc|gcm|netListener|error|deleted|fatalError)/log(?:\\.back)?\\.txt");
    private static final Pattern ANON_MEMBER=Pattern.compile("other/(?:thread/)?member-[0-9]{1,4}\\.(?i:txt|log|html)|other/meta-[0-9]{1,4}/sys-info\\.html");
    private static String canonicalName(String name,int ordinal){
        if(name.equals("sys-info.html")||name.equals("cisExport-report.txt")||KNOWN_MEMBER.matcher(name).matches()||ANON_MEMBER.matcher(name).matches())return name;
        if(name.endsWith("/sys-info.html"))return "other/meta-"+ordinal+"/sys-info.html";
        String lower=name.toLowerCase(Locale.ROOT);
        // Preserve extension casing: the report reader ignores uppercase .TXT/.LOG.
        // Renaming them to lower case would manufacture parseable evidence.
        String ext=name.substring(name.lastIndexOf('.'));
        boolean thread=lower.matches("(?:.*/)?thread/[^/]+");
        return "other/"+(thread?"thread/":"")+"member-"+ordinal+ext;
    }

    private static String read(Member member,long[] total,boolean aggressive,Map<String,String> sites)throws IOException{
        try(InputStream in=member.open();ByteArrayOutputStream buffer=new ByteArrayOutputStream()){
            byte[] chunk=new byte[8192];
            for(int n;(n=in.read(chunk))!=-1;){
                total[0]+=n;
                if(total[0]>MAX_EXPANDED || buffer.size()+n>MAX_TEXT)
                    throw new IOException("Expanded log export exceeds size limit");
                for(int i=0;i<n;i++)if(chunk[i]==0)throw new IOException("Unrecognised log encoding");
                buffer.write(chunk,0,n);
            }
            String text=new String(buffer.toByteArray(),StandardCharsets.ISO_8859_1);
            return filterText(member.name(),text,aggressive,sites);
        }
    }
}
