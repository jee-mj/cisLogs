// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import java.io.*;
import java.time.*;
import java.time.format.*;
import java.util.*;
import java.util.regex.*;

/** Work-day evidence selection. Header date is the observation date; job Date is not. */
final class LogDayScope {
    private static final Pattern FRAME=Pattern.compile("(?m)^([0-9]{4}-[0-9]{2}-[0-9]{2}) ([0-9]{2}:[0-9]{2}:[0-9]{2})\\.[0-9]+: ");
    private static final Pattern FIELD=Pattern.compile("(?m)^([^\\r\\n]*?\\b)([A-Za-z]+)=([^\\r\\n]*)");
    private static final Pattern SCREEN=Pattern.compile("com\\.sicab\\.cisdriver3\\.activity\\.JobPickupActivity - loadData\\(\\) \\(jobId: ([0-9]{1,10}), lineNo: 1\\)");
    private static final Pattern DRIVER=Pattern.compile("(?i)(?:^|[>\\r\\n])\\h*Driver\\h+No\\h*:\\h*([0-9]{1,8})(?=\\h|[<\\r\\n]|$)");
    private static final Pattern LOGIN=Pattern.compile("Logged in: (?:true|false) (\\d{2}/\\d{2}/\\d{4}) (\\d{2}:\\d{2}:\\d{2})");
    private static final Set<String> JOB=new HashSet<>(Arrays.asList("SanitizationConflict","MsgType","Date","JobID","JobNo","FrLegId","ToLegId","FrCoy","FrLoc","ToCoy","ToLoc","TimePU","TimeDel","FrArrTime","ToArrTime"));
    private static final Set<String> ACTION=new HashSet<>(Arrays.asList("SanitizationConflict","MsgType","Date","Time","JobID","JobNo","LegId","LegID","LegNo","Status","ArriveDate","ArriveTime"));
    private static final Set<String> TYPES=new HashSet<>(Arrays.asList("P","D","Arrive","Logoff"));
    private static final Set<String> JOB_TIMES=new HashSet<>(Arrays.asList("TimePU","TimeDel","FrArrTime","ToArrTime"));
    private static final int ID_MAX=10000;
    private final String day;
    private final Set<String> referenced=new HashSet<>();
    private final Set<String> timeEvidence=new HashSet<>();
    LogDayScope(LocalDate date){day=date.toString();}
    private static boolean validDate(String s){try{LocalDate.parse(s);return true;}catch(Exception ignored){return false;}}
    private static boolean validTime(String s){try{LocalTime.parse(s);return true;}catch(Exception ignored){return false;}}
    private static final class Frame {
        String date,header,body;
        List<LogRecordJson.Field> json;
        Map<String,List<String>> fields=new LinkedHashMap<>();
        Frame(String date,String header,String body) {this.date=date;this.header=header;this.body=body;
            if(body.trim().startsWith("{")){
                // Day-only local retention may keep unfamiliar same-day JSON verbatim, but
                // ordinary filtering refuses unsupported formats and old unknown bodies are not linked.
                try{json=LogRecordJson.parse(body);for(LogRecordJson.Field f:json) fields.computeIfAbsent(canonical(f.key),k->new ArrayList<>()).add(f.value.trim());}
                catch(IOException ignored){json=null;}
                return;
            }
            Matcher m=FIELD.matcher(body);
            while(m.find()) if(m.end(2)-m.start()<200)fields.computeIfAbsent(canonical(m.group(2)),k->new ArrayList<>()).add(m.group(3).trim());
        }
        private static String canonical(String key){
            for(String k:JOB)if(k.equalsIgnoreCase(key))return k;
            for(String k:ACTION)if(k.equalsIgnoreCase(key))return k;
            return key;
        }
        boolean conflict(){
            Set<String> seen=new HashSet<>();
            for(Map.Entry<String,List<String>> e:fields.entrySet()){
                String k=e.getKey().toLowerCase(Locale.ROOT);
                if(k.equals("sanitizationconflict")&&e.getValue().contains("1"))return true;
                if(LogExportFilter.REPORT_KEYS.contains(k)&&(!seen.add(k)||e.getValue().size()>1))return true;
            }
            return false;
        }
        List<String> values(String key){return fields.getOrDefault(key,Collections.emptyList());}
        boolean has(String key,String value){return values(key).contains(value);}
        boolean action(){return values("MsgType").stream().anyMatch(TYPES::contains);}
        boolean job(){return has("MsgType","J");}
        boolean otherAction(String day){return action()&&!values("Date").isEmpty()&&!has("Date",day)&&values("Date").stream().allMatch(LogDayScope::validDate);}
        boolean selectedAction(String day){return action() && (has("Date",day) || has("ArriveDate",day));}
        boolean selectedTime(String day){for(String k:JOB_TIMES)for(String v:values(k))if(v.startsWith(day+" "))return true;return false;}
    }
    private interface Consumer {void accept(Frame f) throws IOException;}
    private static void frames(String text,Consumer consumer) throws IOException {
        Matcher m=FRAME.matcher(text);
        int start=-1, body=0;String date=null;
        while(m.find()){
            if(start>=0)consumer.accept(new Frame(date,text.substring(start,body),text.substring(body,m.start())));
            start=m.start();body=m.end();date=validDate(m.group(1))&&validTime(m.group(2))?m.group(1):null;
        }
        if(start>=0)consumer.accept(new Frame(date,text.substring(start,body),text.substring(body)));
        // A prefix without its own timestamp cannot be attributed to the selected date.
    }
    private void add(Set<String> set,String value)throws IOException{
        if(set.add(value)&&set.size()>ID_MAX)throw new IOException("Work-day evidence limit exceeded");
    }
    void inspect(String name,String text)throws IOException {
        if(!isLog(name))return;
        frames(text,f->{
            if(day.equals(f.date)&&!f.otherAction(day)||f.selectedAction(day)||f.job()&&f.selectedTime(day)){
                if(f.action()||f.job())for(String id:f.values("JobID"))if(id.matches("[0-9]{1,10}"))add(referenced,id);
                if(day.equals(f.date)&&isDebug(name)){
                    Matcher m=SCREEN.matcher(f.body.trim());if(m.matches())add(referenced,m.group(1));
                }
            }
            if(f.job())for(String id:f.values("JobID"))if(id.matches("[0-9]{1,10}"))
                for(String k:JOB_TIMES)for(String v:f.values(k))if(v.startsWith(day+" "))add(timeEvidence,id+"\n"+k);
        });
    }
    private static boolean isDebug(String n){return n.equals("debug/log.txt")||n.equals("debug/log.back.txt");}
    private static boolean isLog(String n){String lower=n.toLowerCase(Locale.ROOT);return !n.equals("cisExport-report.txt")&&(lower.endsWith(".txt")||lower.endsWith(".log"));}
    private String minimal(Frame f,Set<String> allowed,boolean job){
        // Preserve conflict evidence while removing private older context. JSON stays JSON:
        // converting compatibility evidence to canonical text would manufacture certainty.
        boolean conflict=f.conflict();
        if(f.json!=null){
            List<LogRecordJson.Field> kept=new ArrayList<>();
            for(LogRecordJson.Field field:f.json){
                String key=Frame.canonical(field.key);
                if(!allowed.contains(key)){if(!job&&LogExportFilter.REPORT_KEYS.contains(key.toLowerCase(Locale.ROOT)))conflict=true;continue;}
                if(job&&JOB_TIMES.contains(key)&&f.values("JobID").stream().noneMatch(id->timeEvidence.contains(id+"\n"+key)))continue;
                kept.add(field);
            }
            return kept.isEmpty()?"":f.header+LogRecordJson.render(kept,conflict);
        }
        StringBuilder out=new StringBuilder(f.header);
        boolean first=true;Matcher m=FIELD.matcher(f.body);
        while(m.find()){
            String originalKey=m.group(2),key=Frame.canonical(originalKey);
            if(m.end(2)-m.start()>=200)continue;
            if(!allowed.contains(key)){if(!job&&LogExportFilter.REPORT_KEYS.contains(key.toLowerCase(Locale.ROOT)))conflict=true;continue;}
            if(job&&JOB_TIMES.contains(key)&&f.values("JobID").stream().noneMatch(id->timeEvidence.contains(id+"\n"+key)))continue;
            if(first&&f.body.startsWith("Sending: "))out.append("Sending: ");
            // Retain original key casing, not a promoted canonical representation.
            out.append(originalKey).append('=').append(m.group(3)).append('\n');first=false;
        }
        if(!first&&conflict&&!out.toString().contains("SanitizationConflict=1"))out.append("SanitizationConflict=1\n");
        return first?"":out.toString();
    }
    String retain(String name,String text)throws IOException {
        if(name.equals("cisExport-report.txt")){
            FinishedReportSchema.validate(text,LocalDate.parse(day));
            String unicode=new String(text.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1),java.nio.charset.StandardCharsets.UTF_8);
            String filtered=FinishedReportSchema.withoutPrivateSuffixes(unicode,LocalDate.parse(day));
            return new String(filtered.getBytes(java.nio.charset.StandardCharsets.UTF_8),java.nio.charset.StandardCharsets.ISO_8859_1);
        }
        if(name.equals("sys-info.html")||name.endsWith("/sys-info.html")){
            if(text.length()>32768)return "";
            // Keep only fields used by the report, never server URLs, location or device metadata.
            StringBuilder safe=new StringBuilder();
            Matcher d=DRIVER.matcher(text);while(d.find())safe.append("Driver No: ").append(d.group(1)).append('\n');
            Matcher l=LOGIN.matcher(text);while(l.find())try{
                LocalDate parsed=LocalDate.parse(l.group(1),DateTimeFormatter.ofPattern("dd/MM/uuuu").withResolverStyle(ResolverStyle.STRICT));
                if(parsed.toString().equals(day)&&validTime(l.group(2)))safe.append(l.group()).append('\n');
            }catch(Exception ignored){}
            return safe.toString();
        }
        if(!isLog(name))return ""; // no dated evidence in other HTML
        StringBuilder output=new StringBuilder();
        frames(text,f->{
            if(day.equals(f.date)){
                // A dated action for another day is not work-day evidence, unless its arrival pair is for this day.
                if(f.otherAction(day)) {
                    if(f.has("ArriveDate",day))output.append(minimal(f,ACTION,false));
                    return;
                }
                output.append(f.header).append(f.body);return;
            }
            if(f.job()&&(f.selectedTime(day)||f.values("JobID").stream().anyMatch(referenced::contains))){
                output.append(minimal(f,JOB,true));return;
            }
            if(f.selectedAction(day))output.append(minimal(f,ACTION,false));
        });
        return output.toString();
    }
}
