// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class DailyReportBackup {
    static final String ENTRY = "cisExport-report.txt";
    static final int MAX_BYTES = 32768;
    private DailyReportBackup() {}

    static String description(LocalDate date) {
        int day=date.getDayOfMonth();
        int last=day%10;
        String suffix=day>=11 && day<=13 ? "th" : last==1 ? "st" : last==2 ? "nd" : last==3 ? "rd" : "th";
        return "[AUTO] "+date.format(DateTimeFormatter.ofPattern("EEEE",Locale.ENGLISH))+" the "+day+suffix;
    }

    static boolean permittedDescription(String text,LocalDate date){
        String generated=description(date);
        return text.isEmpty()||text.equals(generated)||text.equals(generated.replace(" the "," ")+" issue");
    }

    static LogArchive.Entry saveSource(LogArchive archive,String driver,LocalDate date,
                                       LocalDateTime captured,InputStream source) throws IOException {
        if ((driver != null && !LogArchive.validDriver(driver)) || !date.equals(captured.toLocalDate()))
            throw new IOException("Invalid source ZIP metadata");
        return archive.storeDescribed(driver,date,captured,null,source,description(date));
    }

    static LogArchive.Entry save(LogArchive archive,String driver,LocalDate date,
                                 LocalDateTime captured,String report) throws IOException {
        if(!LogArchive.validDriver(driver) || !date.equals(captured.toLocalDate()) ||
            report==null || !report.startsWith("Date: "+date.format(DateTimeFormatter.BASIC_ISO_DATE)+"\n"))
            throw new IOException("Invalid daily report metadata");
        // Length is checked before and after UTF-8 encoding.
        if(report.length()>MAX_BYTES)throw new IOException("Report is too large");
        byte[] text=report.getBytes(StandardCharsets.UTF_8);
        if(text.length>MAX_BYTES)throw new IOException("Report is too large");
        ByteArrayOutputStream output=new ByteArrayOutputStream();
        try(ZipOutputStream zip=new ZipOutputStream(output)) {
            zip.putNextEntry(new ZipEntry(ENTRY));
            zip.write("UNVERIFIED input-derived report. Check all fields before sharing.\n\n".getBytes(StandardCharsets.UTF_8));
            zip.write(text);zip.closeEntry();
        }
        return archive.storeDescribed(driver,date,captured,null,new ByteArrayInputStream(output.toByteArray()),description(date));
    }
}
