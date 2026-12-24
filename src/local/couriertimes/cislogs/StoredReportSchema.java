// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.time.LocalDate;
import java.util.*;

/** Authoritative user-facing renderings are bounded typed records, not arbitrary private log text. */
final class StoredReportSchema {
    static final class Cache {
        final String text;final boolean finished;
        Cache(String text,boolean finished){this.text=text;this.finished=finished;}
    }
    private StoredReportSchema(){}
    static String utf8(byte[] bytes)throws IOException{
        if(bytes.length>65536)throw new IOException("Report sidecar exceeds bounds");
        try{return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString().replace("\r\n","\n");}
        catch(CharacterCodingException e){throw new IOException("Invalid report sidecar encoding",e);}
    }
    static Cache cache(byte[] bytes,String driver,LocalDate date,boolean original)throws IOException{
        String raw=utf8(bytes);int n=raw.indexOf('\n');if(n<0)throw new IOException("Missing report cache format");
        String kind=raw.substring(0,n),text=raw.substring(n+1);boolean finished;
        if(original){if(!kind.equals("original-times-v1"))throw new IOException("Invalid original report format");finished=false;}
        else if(kind.equals("times-v1")||kind.equals("times-v2"))finished=false;
        else if(kind.equals("finished-v1")||kind.equals("finished-v2"))finished=true;
        else throw new IOException("Invalid report cache format");
        if(original||kind.endsWith("-v2")){
            String identity="Driver: "+driver+"\n";
            if(!text.startsWith(identity))throw new IOException("Report driver mismatch");
            text=text.substring(identity.length());
        }
        if(!text.startsWith("Date: "+date.format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE)+"\n"))throw new IOException("Report date mismatch");
        FinishedReportSchema.validateText(text,date,finished,!original);
        return new Cache(text.endsWith("\n")?text:text+"\n",finished);
    }
    static byte[] encode(String text,String driver,LocalDate date,boolean finished,boolean original)throws IOException{
        FinishedReportSchema.validateText(text,date,finished&&!original,!original);
        return ((original?"original-times-v1":finished?"finished-v2":"times-v2")+"\nDriver: "+driver+"\n"+text).getBytes(StandardCharsets.UTF_8);
    }
    static String[] corrections(byte[] bytes)throws IOException{
        String raw=utf8(bytes);String[] rows=raw.split("\n",-1);
        if(rows.length==5&&rows[4].isEmpty())rows=Arrays.copyOf(rows,4);
        if(rows.length!=4)throw new IOException("Invalid correction count");
        try{
            for(int i=0;i<rows.length;i++){
                if(rows[i].isEmpty())continue;
                if(FinishedReportSchema.SENSITIVE.matcher(rows[i]).find()||rows[i].codePoints().anyMatch(c->Character.isISOControl(c)||Character.getType(c)==Character.FORMAT||Character.getType(c)==Character.LINE_SEPARATOR||Character.getType(c)==Character.PARAGRAPH_SEPARATOR))throw new IOException("Invalid private correction field");
                rows[i]=TimeCorrections.normalize(i,rows[i]);
            }
        }catch(IllegalArgumentException e){throw new IOException("Invalid report correction",e);}
        return rows;
    }
    static String odometer(byte[] bytes)throws IOException{
        String raw=utf8(bytes);if(!raw.matches("[0-9]{1,9}"))throw new IOException("Invalid odometer sidecar");return raw;
    }
    static Map<String,byte[]> privacyFilteredSidecars(String driver,LocalDate date,Map<String,byte[]> fields)throws IOException{
        Map<String,byte[]> safe=new LinkedHashMap<>();
        for(Map.Entry<String,byte[]> f:fields.entrySet()){
            String kind=f.getKey().replaceFirst("\\.(?:new|bak)$","");
            switch(kind){
                case "times":case "original-report":{
                    boolean original=kind.equals("original-report");Cache c=cache(f.getValue(),driver,date,original);
                    safe.put(f.getKey(),encode(FinishedReportSchema.withoutPrivateSuffixes(c.text,date),driver,date,c.finished,original));break;
                }
                case "corrections":{
                    String[] rows=corrections(f.getValue());
                    for(int i=1;i<=2;i++){int space=rows[i].indexOf(' ');if(space>=0)rows[i]=rows[i].substring(0,space);}
                    safe.put(f.getKey(),(String.join("\n",rows)+"\n").getBytes(StandardCharsets.UTF_8));break;
                }
                case "odometer":safe.put(f.getKey(),odometer(f.getValue()).getBytes(StandardCharsets.US_ASCII));break;
                case "import-kind":case "retention-mode":{
                    String value=utf8(f.getValue());if(Arrays.asList("source","report","full","aggressive","baseline").contains(value))safe.put(f.getKey(),f.getValue());break;
                }
                default:break;
            }
        }
        return safe;
    }
    static void validateSidecars(String driver,LocalDate date,Map<String,byte[]> fields)throws IOException{
        for(Map.Entry<String,byte[]> field:fields.entrySet()){
            String kind=field.getKey().replaceFirst("\\.(?:new|bak)$","");
            switch(kind){
                case "times":cache(field.getValue(),driver,date,false);break;
                case "original-report":cache(field.getValue(),driver,date,true);break;
                case "corrections":corrections(field.getValue());break;
                case "odometer":odometer(field.getValue());break;
                default:break;
            }
        }
    }
}
