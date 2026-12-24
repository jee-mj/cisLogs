// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import java.io.IOException;
import java.nio.charset.*;
import java.nio.ByteBuffer;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;

/** Validate the bounded existing rendered-report format, never arbitrary log text disguised as one. */
final class FinishedReportSchema {
    private static final String HEADER="UNVERIFIED input-derived report. Check all fields before sharing.";
    private static final List<String> LABELS=Arrays.asList("Login","First Arrival","Last Delivery","Logoff","Odometer");
    private static final String TIME="(?:(?:[01][0-9]|2[0-3])[0-5][0-9]|UNKNOWN)";
    static final Pattern SENSITIVE=Pattern.compile("(?i)(?:\\b(?:Msg|MsgType|Gps|Contact|ToCont|RecvInfo|Pod|PodName|Extra|ExtraHtml|Client|WaitName|MsgOwner|MsgTitle|MsgCat)\\h*[:=]|\\b(?:Base|Query|Inquiry|Enquiry)\\h*[:=])");
    private FinishedReportSchema(){}
    static void validate(String latin,LocalDate date)throws IOException {
        if(latin.length()>33000)throw new IOException("Rendered report exceeds bounds");
        final String report;
        try{report=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(latin.getBytes(StandardCharsets.ISO_8859_1))).toString();}
        catch(CharacterCodingException e){throw new IOException("Unsupported rendered report encoding");}
        validateText(report,date,true,true);
    }
    static String withoutPrivateSuffixes(String report,LocalDate date)throws IOException{
        validateText(report,date,true,true);
        StringBuilder out=new StringBuilder();
        for(String line:report.replace("\r\n","\n").split("\n")){
            if(line.startsWith("First Arrival: ")||line.startsWith("Last Delivery: ")){
                int sep=line.indexOf(": ");String val=line.substring(sep+2);int space=val.indexOf(' ');
                if(space>=0)line=line.substring(0,sep+2)+val.substring(0,space);
            }else if(!line.isEmpty()&&!line.equals(HEADER)&&!line.startsWith("Date: ")&&!line.startsWith("Login: ")&&!line.startsWith("Logoff: ")&&!line.startsWith("Odometer: "))continue;
            out.append(line).append('\n');
        }
        return out.toString();
    }
    static void validateText(String report,LocalDate date,boolean allowSignature,boolean allowOdometer)throws IOException {
        if(report.length()>33000)throw new IOException("Rendered report exceeds bounds");
        List<String> lines=new ArrayList<>(Arrays.asList(report.replace("\r\n","\n").split("\n",-1)));
        while(!lines.isEmpty()&&lines.get(lines.size()-1).isEmpty())lines.remove(lines.size()-1);
        if(!lines.isEmpty()&&lines.get(0).equals(HEADER)){lines.remove(0);if(!lines.isEmpty()&&lines.get(0).isEmpty())lines.remove(0);}
        if(lines.isEmpty()||!lines.remove(0).equals("Date: "+date.format(DateTimeFormatter.BASIC_ISO_DATE)))throw new IOException("Rendered report date mismatch");
        int last=-1;boolean signature=false;int mandatory=0;
        for(int i=0;i<lines.size();i++){
            String line=lines.get(i);
            if(line.length()>300||line.codePoints().anyMatch(c->Character.isISOControl(c)||Character.getType(c)==Character.FORMAT||Character.getType(c)==Character.LINE_SEPARATOR||Character.getType(c)==Character.PARAGRAPH_SEPARATOR)||SENSITIVE.matcher(line).find())
                throw new IOException("Unsupported rendered report content");
            int idx=-1;String value=null;
            for(int n=0;n<LABELS.size();n++)if(line.startsWith(LABELS.get(n)+": ")){idx=n;value=line.substring(LABELS.get(n).length()+2);break;}
            if(idx>=0){
                if(signature||idx<=last)throw new IOException("Duplicate or out-of-order report field");
                last=idx;if(idx<4)mandatory|=1<<idx;
                boolean valid;
                if(idx==0||idx==3)valid=value.matches(TIME);
                else if(idx==4)valid=allowOdometer&&value.matches("[0-9]{1,9} km");
                else valid=value.matches("~?"+TIME+"(?: [^\\r\\n]{1,256})?");
                if(!valid)throw new IOException("Unsupported rendered report value");
            }else{
                // A signature is a single final name-like line, not arbitrary prose or a labelled log field.
                if(!allowSignature||signature||i!=lines.size()-1||line.length()>120||!line.matches("[\\p{L}\\p{M}][\\p{L}\\p{M}\\p{N} .,'’\\-]{0,119}"))
                    throw new IOException("Unsupported rendered report field");
                signature=true;
            }
        }
        if(mandatory!=15)throw new IOException("Incomplete rendered report");
    }
}
