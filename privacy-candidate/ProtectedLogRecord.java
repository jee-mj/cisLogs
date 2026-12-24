// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import java.io.*;
import java.nio.*;
import java.nio.channels.*;
import java.time.*;
import java.util.*;

/** Authenticated record payload: bounded metadata/sidecars followed by original or scoped ZIP. */
final class ProtectedLogRecord {
    private static final int MAGIC=0x4349534c,VERSION=1;
    static final Set<String> SIDECARS=Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "times","times.new","times.bak","odometer","odometer.new","odometer.bak","corrections","corrections.new","corrections.bak","legacy.properties","migration-id","migration-origin","import-kind","retention-mode","debug-restored","original-report","original-verified","times-derived","privacy-policy","endpoint-labels","endpoint-label-origin","portable-transfer")));
    final String driver,title,description;
    final LocalDate date;final LocalDateTime captured;
    final Map<String,byte[]> sidecars;
    ProtectedLogRecord(String driver,LocalDate date,LocalDateTime captured,String title,String description,Map<String,byte[]> sidecars)throws IOException{
        if(driver==null||!driver.matches("[0-9]{1,8}")||date==null||captured==null||title==null||title.length()>80||description==null||description.length()>1000)
            throw new IOException("Invalid record metadata");
        this.driver=driver;this.date=date;this.captured=captured;this.title=title;this.description=description;
        Map<String,byte[]> copy=new LinkedHashMap<>();long total=0;
        for(Map.Entry<String,byte[]> item:sidecars.entrySet()){
            byte[] b=item.getValue();if(!SIDECARS.contains(item.getKey())||b==null||b.length>65536||(total+=b.length)>(128<<10))throw new IOException("Invalid sidecar");
            copy.put(item.getKey(),b.clone());
        }
        this.sidecars=Collections.unmodifiableMap(copy);
    }
    void write(OutputStream out)throws IOException {
        DataOutputStream d=new DataOutputStream(out);
        d.writeInt(MAGIC);d.writeInt(VERSION);d.writeUTF(driver);d.writeUTF(date.toString());d.writeUTF(captured.toString());d.writeUTF(title);d.writeUTF(description);
        d.writeInt(sidecars.size());for(Map.Entry<String,byte[]> item:sidecars.entrySet()){d.writeUTF(item.getKey());d.writeInt(item.getValue().length);d.write(item.getValue());}d.flush();
    }
    static ProtectedLogRecord read(SeekableByteChannel channel)throws IOException{
        channel.position(0);ProtectedLogRecord record=readMetadata(new DataInputStream(Channels.newInputStream(channel)));
        if(channel.size()-channel.position()<=0||channel.size()-channel.position()>(64L<<20))throw new IOException("Invalid ZIP length");
        return record;
    }
    static ProtectedLogRecord readMetadata(DataInputStream d)throws IOException{
        if(d.readInt()!=MAGIC||d.readInt()!=VERSION)throw new IOException("Invalid log record format");
        try{
            String driver=d.readUTF();LocalDate date=LocalDate.parse(d.readUTF());LocalDateTime captured=LocalDateTime.parse(d.readUTF());String title=d.readUTF(),description=d.readUTF();
            int count=d.readInt();if(count<0||count>SIDECARS.size())throw new IOException("Invalid sidecar count");
            Map<String,byte[]> sidecars=new LinkedHashMap<>();long total=0;
            for(int i=0;i<count;i++){String k=d.readUTF();int n=d.readInt();
                if(!SIDECARS.contains(k)||n<0||n>65536||(total+=n)>(128<<10)||sidecars.containsKey(k))throw new IOException("Invalid sidecar");
                byte[] b=new byte[n];d.readFully(b);sidecars.put(k,b);
            }
            return new ProtectedLogRecord(driver,date,captured,title,description,sidecars);
        }catch(java.time.DateTimeException e){throw new IOException("Invalid record date",e);}
    }
    static SeekableByteChannel zipSlice(SeekableByteChannel channel)throws IOException{
        long start=channel.position(),length=channel.size()-start;
        if(length<=0)throw new IOException("Missing ZIP");
        return new SeekableByteChannel(){
            public int read(ByteBuffer dst)throws IOException{
                long remaining=length-position();if(remaining<=0)return -1;
                int limit=dst.limit();try{if(remaining<dst.remaining())dst.limit(dst.position()+(int)remaining);return channel.read(dst);}finally{dst.limit(limit);}
            }
            public int write(ByteBuffer b){throw new NonWritableChannelException();}
            public long position()throws IOException{return channel.position()-start;}
            public SeekableByteChannel position(long pos)throws IOException{if(pos<0||pos>length)throw new IOException("Invalid ZIP offset");channel.position(start+pos);return this;}
            public long size(){return length;}
            public SeekableByteChannel truncate(long n){throw new NonWritableChannelException();}
            public boolean isOpen(){return channel.isOpen();}
            public void close()throws IOException{channel.close();}
        };
    }
}
