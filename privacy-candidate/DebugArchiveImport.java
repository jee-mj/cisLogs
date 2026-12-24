// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.regex.*;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;

/** Strict reader for this app's own flat USTAR diagnostic bundles. No path extraction. */
final class DebugArchiveImport {
    private static final Pattern NAME=Pattern.compile("([0-9]{1,8})_([0-9]{6})_DAILY_([0-9]{10})(?:_([2-9]|[1-9][0-9]{1,3}))?\\.zip");
    static final int MAX_META=160<<10;
    static final long MAX_TOTAL=(512L<<20)+(2L<<20);
    static final class Member{
        final String name;final long size,mtime;final boolean metadata,calendarMarks;
        Member(String name,long size,long mtime,boolean metadata){this(name,size,mtime,metadata,false);}
        Member(String name,long size,long mtime,boolean metadata,boolean calendarMarks){this.name=name;this.size=size;this.mtime=mtime;this.metadata=metadata;this.calendarMarks=calendarMarks;}
        Matcher match()throws IOException{Matcher m=NAME.matcher(name);if(!m.matches())throw new IOException("Invalid diagnostic member");return m;}
        ProtectedLogRecord fallback()throws IOException{
            Matcher m=match();
            try{
                LocalDate date=LocalDate.parse(m.group(2),LogArchive.DAY);
                String capture=m.group(3);LocalDate cday=LocalDate.parse(capture.substring(0,6),LogArchive.DAY);
                if(!LogArchive.DAY.format(date).equals(m.group(2))||!LogArchive.DAY.format(cday).equals(capture.substring(0,6)))throw new IOException("Invalid diagnostic date");
                int hour=Integer.parseInt(capture.substring(6,8)),sec=Integer.parseInt(capture.substring(8,10));
                LocalDateTime actual=LocalDateTime.ofInstant(Instant.ofEpochSecond(mtime),ZoneId.systemDefault());
                LocalDateTime stamp=cday.atTime(hour,0,sec);
                if(actual.toLocalDate().equals(cday)&&actual.getHour()==hour&&actual.getSecond()==sec)stamp=actual;
                return new ProtectedLogRecord(m.group(1),date,stamp,"","",Collections.emptyMap());
            }catch(RuntimeException e){throw new IOException("Invalid diagnostic date",e);}
        }
        void check(ProtectedLogRecord record)throws IOException{
            Matcher m=match();
            if(!m.group(1).equals(record.driver)||!m.group(2).equals(LogArchive.DAY.format(record.date))||
                !m.group(3).equals(LogArchive.FILE_TIME.format(record.captured)))throw new IOException("Diagnostic metadata identity mismatch");
        }
    }
    interface Consumer{void accept(Member member,InputStream input)throws IOException,java.security.GeneralSecurityException;}
    static void read(InputStream source,Consumer consumer)throws IOException,java.security.GeneralSecurityException{
        Set<String> names=new HashSet<>();long total=0;
        // The app writes a plain gzip header (no external filename/comment fields).
        // Bound compressed input as well as inflated tar data.
        InputStream limited=new FilterInputStream(source){
            long count=0;private void use(int n)throws IOException{if(n>0&&(count+=n)>(600L<<20))throw new IOException("Compressed diagnostic archive exceeds bounds");}
            public int read()throws IOException{int b=super.read();if(b>=0)use(1);return b;}
            public int read(byte[] b,int off,int len)throws IOException{int n=super.read(b,off,len);use(n);return n;}
        };
        // Single gzip member is the format emitted by both legacy and portable exporters.
        // Share a mark/reset buffer with the decompressor so unread compressed bytes are
        // visible after its trailer; never parse a second header's unbounded metadata.
        BufferedInputStream header=new BufferedInputStream(limited,16384);
        header.mark(10);
        byte[] prefix=new byte[10];new DataInputStream(header).readFully(prefix);
        if((prefix[0]&255)!=31||(prefix[1]&255)!=139||prefix[2]!=8||prefix[3]!=0)throw new IOException("Unsupported diagnostic gzip header");
        header.reset();
        try(GzipCompressorInputStream gzip=GzipCompressorInputStream.builder().setInputStream(header).setDecompressConcatenated(false).get();DataInputStream in=new DataInputStream(gzip)){
            byte[] h=new byte[512];
            while(true){
                in.readFully(h);
                if(zero(h)){
                    in.readFully(h);if(!zero(h)||in.read()!=-1)throw new IOException("Invalid diagnostic archive terminator");
                    if(header.read()!=-1)throw new IOException("Trailing data after diagnostic gzip member");
                    if(names.isEmpty())throw new IOException("Empty diagnostic archive");return;
                }
                long checksum=octal(h,148,8);long sum=0;
                for(int i=0;i<512;i++)sum+=(i>=148&&i<156)?32:(h[i]&255);
                if(checksum!=sum||(h[156]!='0'&&h[156]!=0)||!text(h,257,6).equals("ustar")||!text(h,345,155).isEmpty())
                    throw new IOException("Unsupported diagnostic tar header");
                String name=text(h,0,100);boolean calendarMarks=name.equals(CalendarMarkTransfer.MEMBER);
                boolean meta=!calendarMarks&&name.endsWith(".meta");String zip=meta?name.substring(0,name.length()-5):name;
                Member member=new Member(zip,octal(h,124,12),octal(h,136,12),meta,calendarMarks);if(!calendarMarks)member.match();
                if(!names.add(name)||names.size()>4000+(names.contains(CalendarMarkTransfer.MEMBER)?1:0)||member.size<=0||member.size>(calendarMarks?CalendarMarkTransfer.MAX_BYTES:meta?MAX_META:LogArchive.MAX_ZIP)||
                    (total+=member.size)>MAX_TOTAL)throw new IOException("Diagnostic archive exceeds bounds");
                InputStream bounded=new InputStream(){
                    long remaining=member.size;
                    public int read()throws IOException{if(remaining==0)return -1;int b=in.read();if(b<0)throw new EOFException();remaining--;return b;}
                    public int read(byte[] b,int off,int len)throws IOException{if(len==0)return 0;if(remaining==0)return -1;int n=in.read(b,off,(int)Math.min(len,remaining));if(n<=0)throw new EOFException();remaining-=n;return n;}
                };
                consumer.accept(member,bounded);if(bounded.read()!=-1)throw new IOException("Incomplete diagnostic member");
                int padding=(int)((512-member.size%512)%512);byte[] pad=new byte[padding];in.readFully(pad);if(!zero(pad))throw new IOException("Invalid diagnostic tar padding");
            }
        }
    }
    private static boolean zero(byte[] b){for(byte v:b)if(v!=0)return false;return true;}
    private static String text(byte[] b,int from,int len)throws IOException{
        int end=from;while(end<from+len&&b[end]!=0){if(b[end]<32||b[end]>126)throw new IOException("Invalid tar string");end++;}
        for(int i=end;i<from+len;i++)if(b[i]!=0)throw new IOException("Invalid tar string padding");
        return new String(b,from,end-from,StandardCharsets.US_ASCII);
    }
    private static long octal(byte[] b,int from,int len)throws IOException{
        String s=new String(b,from,len,StandardCharsets.US_ASCII);
        if(!s.matches(" *[0-7]{1,12}[\u0000 ]*"))throw new IOException("Invalid tar numeric field");
        s=s.replace("\u0000","").trim();
        if(!s.matches("[0-7]{1,12}"))throw new IOException("Invalid tar numeric field");
        try{return Long.parseLong(s,8);}catch(NumberFormatException e){throw new IOException("Invalid tar numeric field",e);}
    }
}
