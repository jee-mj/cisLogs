// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;

/** A date-only, bounded portable calendar annotation. No driver or location data. */
final class CalendarMarkTransfer {
    static final String MEMBER="cislogs-calendar-marks.v1";
    private static final String HEADER="cislogs-calendar-marks-v1\n";
    static final int MAX_MARKS=10000,MAX_BYTES=HEADER.length()+MAX_MARKS*11;
    private CalendarMarkTransfer(){}
    static void validate(LocalDate date)throws IOException{
        if(date==null||date.getYear()<1||date.getYear()>9999)throw new IOException("Invalid calendar mark date");
    }
    static LocalDate parse(String text)throws IOException{
        if(!text.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"))throw new IOException("Invalid calendar mark date");
        try{LocalDate date=LocalDate.parse(text);validate(date);if(!date.toString().equals(text))throw new IOException("Invalid calendar mark date");return date;}
        catch(java.time.DateTimeException failure){throw new IOException("Invalid calendar mark date");}
    }
    static byte[] encode(Collection<LocalDate> dates)throws IOException{
        if(dates.size()>MAX_MARKS)throw new IOException("Calendar mark limit exceeded");
        StringBuilder text=new StringBuilder(HEADER);
        for(LocalDate date:new TreeSet<>(dates)){validate(date);text.append(date).append('\n');}
        return text.toString().getBytes(StandardCharsets.US_ASCII);
    }
    static Set<LocalDate> read(InputStream in)throws IOException{
        ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[4096];
        for(int n;(n=in.read(b))!=-1;){if(n<=0||n>MAX_BYTES-out.size())throw new IOException("Calendar mark manifest exceeds bounds");out.write(b,0,n);}
        byte[] raw=out.toByteArray();for(byte v:raw)if((v&255)>127)throw new IOException("Invalid calendar mark manifest encoding");
        String value=new String(raw,StandardCharsets.US_ASCII);
        if(!value.startsWith(HEADER)||!value.endsWith("\n"))throw new IOException("Unsupported calendar mark manifest");
        Set<LocalDate> dates=new TreeSet<>();
        String remainder=value.substring(HEADER.length());
        if(!remainder.isEmpty())for(String line:remainder.substring(0,remainder.length()-1).split("\n",-1)){
            LocalDate date=parse(line);if(!dates.add(date)||dates.size()>MAX_MARKS)throw new IOException("Duplicate or excessive calendar marks");
        }
        if(dates.isEmpty()||!Arrays.equals(raw,encode(dates)))throw new IOException("Noncanonical calendar mark manifest");
        return dates;
    }
}
