// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import java.io.*;
import java.nio.channels.SeekableByteChannel;
import java.util.*;
import java.util.zip.CRC32;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;

/** Central-directory based ZIP reading directly over authenticated plaintext channel. */
final class ProtectedZipSource implements LogExportFilter.Source {
    private final ZipFile zip;
    ProtectedZipSource(SeekableByteChannel clear)throws IOException{
        // No plaintext ZIP file is ever written. Limit to the normal stored/deflate methods.
        try{zip=ZipFile.builder().setSeekableByteChannel(clear).setMaxNumberOfDisks(1).setIgnoreLocalFileHeader(false).get();}
        catch(IOException|RuntimeException e){clear.close();throw e;}
    }
    public List<LogExportFilter.Member> members()throws IOException {
        Enumeration<ZipArchiveEntry> entries=zip.getEntries();List<LogExportFilter.Member> result=new ArrayList<>();
        while(entries.hasMoreElements()){
            if(result.size()>=4096)throw new IOException("Unsupported ZIP member count");
            ZipArchiveEntry entry=entries.nextElement();
            if(entry.isUnixSymlink()||(!entry.isDirectory()&&(entry.getMethod()!=0&&entry.getMethod()!=8))||
                entry.getSize()<0||entry.getCompressedSize()<0||entry.getCrc()<0||!zip.canReadEntryData(entry))
                throw new IOException("Unsupported ZIP member encoding or kind");
            result.add(new LogExportFilter.Member(){
                public String name(){return entry.getName();}
                public boolean directory(){return entry.isDirectory();}
                public long size(){return entry.getSize();}
                public InputStream open()throws IOException{
                    InputStream raw=zip.getInputStream(entry);if(raw==null)throw new IOException("Missing ZIP member");
                    return new FilterInputStream(raw){
                        final CRC32 crc=new CRC32();long count=0;
                        private void checkEnd()throws IOException {if(count!=entry.getSize()||crc.getValue()!=entry.getCrc())throw new IOException("ZIP member integrity failure");}
                        @Override public int read()throws IOException {int v=super.read();if(v<0)checkEnd();else{count++;crc.update(v);}return v;}
                        @Override public int read(byte[] b,int off,int len)throws IOException{int n=super.read(b,off,len);if(n<0)checkEnd();else{count+=n;crc.update(b,off,n);}return n;}
                    };
                }
            });
        }
        return result;
    }
    public void close()throws IOException{zip.close();}
}
