// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.zip.*;
import java.util.regex.*;

final class LogArchive {
    static final long MAX_ZIP = 64L << 20;
    static final long MAX_STORE = 512L << 20;
    static final int MAX_FILES = 2000;
    static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyMMdd", Locale.ROOT);
    static final DateTimeFormatter LABEL = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT);
    static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyMMddHHss", Locale.ROOT);
    private static final DateTimeFormatter STORAGE_TIME = DateTimeFormatter.ofPattern("uuuuMMddHHmmss", Locale.ROOT);
    private static final long MAX_SYS_INFO = 32768;
    static final int TITLE_LIMIT = 80;
    static final int DESCRIPTION_LIMIT = 1000;
    private static final Pattern SOURCE_DRIVER =
        Pattern.compile("^([0-9]{1,8})_logs(?: \\([0-9]+\\))?\\.zip$", Pattern.CASE_INSENSITIVE);
    private static final Pattern SYSTEM_DRIVER =
        Pattern.compile("(?:^|[>\\r\\n])\\h*Driver\\h+No\\h*:\\h*([0-9]{1,8})(?=\\h|[<\\r\\n]|$)", Pattern.CASE_INSENSITIVE);
    private final File root;
    private final Backend backend;
    private final java.util.function.BooleanSupplier aggressive;
    static final String AGGRESSIVE_SETTING="aggressive_sanitization";
    static final boolean AGGRESSIVE_DEFAULT=true;
    private static final Object SCOPE_IMPORT_LOCK=new Object();
    private static final Pattern SCOPE_TEMP=Pattern.compile("scoped-import-(?:raw|clean)-[0-9]+\\.part");

    enum Scope {
        DAILY, DAY_BUNDLE, MONTHLY, YEARLY, ALL;
        String fileLabel() { return this==DAY_BUNDLE ? "DAILY" : name(); }
        boolean isSingleZip() { return this==DAILY; }
        boolean includesAllDrivers() { return this==DAY_BUNDLE || this==ALL; }
    }

    static final class MissingDriverException extends IOException {
        MissingDriverException() { super("Driver number not found in the ZIP. Enter it to store the backup."); }
    }

    static final class Entry {
        final String driver;
        final LocalDate date;
        final LocalDateTime captured;
        final File zip;
        final String title;
        final String description;
        final boolean named;
        boolean backdated() { return date.isBefore(captured.toLocalDate()); }
        String displayLabel() { return !description.trim().isEmpty()?description:named?title:""; }
        String rowTimestamp() { return DateTimeFormatter.ofPattern("MMddHHmmss", Locale.ROOT).format(captured); }

        Entry(String driver, LocalDate date, LocalDateTime captured, File zip, String title, String description) {
            this.driver = driver;
            this.date = date;
            this.captured = captured;
            this.zip = zip;
            this.named = title != null && !title.trim().isEmpty();
            this.title = named ? title : LABEL.format(captured);
            this.description = description == null ? "" : description;
        }
    }

    static final Comparator<Entry> RECENT_FIRST=Comparator.comparing((Entry e)->e.captured)
        .thenComparing(e->!e.displayLabel().trim().isEmpty()).thenComparing(e->e.zip.getName()).reversed();

    static final class DebugImportResult{
        final int imported,duplicates,omittedAnnotations,marksAdded,enriched;
        DebugImportResult(int imported,int duplicates,int omittedAnnotations,int marksAdded,int enriched){this.imported=imported;this.duplicates=duplicates;this.omittedAnnotations=omittedAnnotations;this.marksAdded=marksAdded;this.enriched=enriched;}
    }

    interface Backend {
        Entry store(String fallback,LocalDate date,LocalDateTime captured,String originalName,InputStream input,String title,String description,boolean aggressive)throws IOException;
        List<Entry> entries()throws IOException;
        Set<LocalDate> markedDates()throws IOException;
        Set<LocalDate> setMarked(LocalDate date,boolean marked)throws IOException;
        Entry updateMetadata(Entry entry,String title,String description)throws IOException;
        Entry updateDetails(Entry entry,String title,String description,byte[] corrections)throws IOException;
        void delete(List<Entry> entries)throws IOException;
        boolean clearData()throws IOException;
        InputStream openZip(Entry entry)throws IOException;
        byte[] readSidecar(Entry entry,String kind)throws IOException;
        void writeSidecar(Entry entry,String kind,byte[] bytes)throws IOException;
        void writeSidecars(Entry entry,Map<String,byte[]> values)throws IOException;
        void export(List<Entry> entries,Scope scope,OutputStream output,boolean full,boolean aggressive)throws IOException;
        DebugImportResult importDebugArchive(InputStream input,boolean restoreCustom)throws IOException;
        String prepareExport(List<Entry> entries,Scope scope,boolean aggressive)throws IOException;
        InputStream openPrepared(String token)throws IOException;
        void discardPrepared(String token);
    }
    LogArchive(File root) { this(root,()->AGGRESSIVE_DEFAULT); }
    LogArchive(File root,java.util.function.BooleanSupplier aggressive) { this.root=root;this.aggressive=aggressive;this.backend=null; }
    LogArchive(Backend backend,java.util.function.BooleanSupplier aggressive) {this.root=null;this.backend=Objects.requireNonNull(backend);this.aggressive=aggressive;}
    static boolean validDriver(String driver) { return driver != null && driver.matches("[0-9]{1,8}"); }

    static String filename(String driver, LocalDate date, Scope scope, LocalDateTime time) {
        if (!validDriver(driver)) throw new IllegalArgumentException("Driver number required");
        return driver + "_" + DAY.format(date) + "_" + scope.fileLabel() + "_" + FILE_TIME.format(time)
                + (scope.isSingleZip() ? ".zip" : ".tar.gz");
    }

    synchronized Entry store(String driver, LocalDate date, LocalDateTime captured, InputStream input) throws IOException {
        return store(driver, date, captured, null, input);
    }

    synchronized Entry store(String fallbackDriver, LocalDate date, LocalDateTime captured, String originalName,
                             InputStream input) throws IOException {
        return storeInternal(fallbackDriver,date,captured,originalName,input,null,null);
    }

    synchronized Entry storeNamed(String fallbackDriver, LocalDate date, LocalDateTime captured, String originalName,
                                  InputStream input, String title, String description) throws IOException {
        if (cleanTitle(title).isEmpty()) throw new IOException("Backup name is required");
        return storeInternal(fallbackDriver,date,captured,originalName,input,cleanTitle(title),cleanDescription(description));
    }

    synchronized Entry storeDescribed(String fallbackDriver,LocalDate date,LocalDateTime captured,String originalName,
                                      InputStream input,String description) throws IOException {
        String label=cleanDescription(description);
        if(label.isEmpty()) throw new IOException("Description is required");
        return storeInternal(fallbackDriver,date,captured,originalName,input,"",label);
    }

    private Entry storeInternal(String fallbackDriver, LocalDate date, LocalDateTime captured, String originalName,
                                InputStream input, String title, String description) throws IOException {
        if (title != null) validateMetadata(title,description);
        if(backend!=null)return backend.store(fallbackDriver,date,captured,originalName,input,title,description,aggressive.getAsBoolean());
        // One owner across archive instances.
        // Clean orphaned files only while holding the same ownership lock as every scoped import.
        synchronized(SCOPE_IMPORT_LOCK){
            if(!root.isDirectory()&&!root.mkdirs()&&!root.isDirectory())throw new IOException("Cannot create archive");
            try(FileChannel lockFile=FileChannel.open(new File(root,".scope-import.lock").toPath(),
                    StandardOpenOption.CREATE,StandardOpenOption.WRITE);FileLock lock=lockFile.lock()){
                File[] candidates=root.listFiles();
                if(candidates==null)throw new IOException("Cannot inspect import storage");
                for(File candidate:candidates)
                    if(SCOPE_TEMP.matcher(candidate.getName()).matches()&&Files.isRegularFile(candidate.toPath(),LinkOption.NOFOLLOW_LINKS))
                        Files.deleteIfExists(candidate.toPath());
                return storeLocked(fallbackDriver,date,captured,originalName,input,title,description);
            }
        }
    }

    private Entry storeLocked(String fallbackDriver, LocalDate date, LocalDateTime captured, String originalName,
                              InputStream input,String title,String description)throws IOException{
        List<Entry> existing = entries();
        long used = existing.stream().mapToLong(e -> e.zip.length()).sum();
        if (existing.size() >= MAX_FILES || used >= MAX_STORE) throw new IOException("Local archive is full");
        if (!root.isDirectory() && !root.mkdirs()) throw new IOException("Cannot create archive");
        File pending = File.createTempFile("scoped-import-raw-", ".part", root);
        File scoped = null;
        try {
            scoped=File.createTempFile("scoped-import-clean-", ".part", root);
            try (OutputStream out = new FileOutputStream(pending)) {
                copy(input, out, Math.min(MAX_ZIP, MAX_STORE - used));
            }
            String driver;
            try (ZipFile zip = new ZipFile(pending)) {
                if (zip.size() == 0) throw new IOException("Empty ZIP");
                driver = embeddedDriver(zip);
            }
            if (driver == null && originalName != null) {
                Matcher match = SOURCE_DRIVER.matcher(originalName);
                if (match.matches()) driver = match.group(1);
            }
            if (driver == null && validDriver(fallbackDriver)) driver = fallbackDriver;
            if (driver == null) throw new MissingDriverException();
            try(OutputStream out=new FileOutputStream(scoped)){LogExportFilter.writeScoped(pending,out,date,aggressive.getAsBoolean());}
            if(scoped.length()>Math.min(MAX_ZIP,MAX_STORE-used))throw new IOException("Scoped ZIP exceeds storage limit");
            File folder = new File(new File(root, driver), date.toString());
            if (!folder.isDirectory() && !folder.mkdirs()) throw new IOException("Cannot create archive");
            File target = new File(folder, STORAGE_TIME.format(captured) + "-" + UUID.randomUUID() + ".zip");
            if (title != null) writeMetadata(target,title,description);
            try {
                Files.move(scoped.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException failure) {
                if (title != null) Files.deleteIfExists(sidecar(target).toPath());
                throw failure;
            }
            return new Entry(driver,date,captured,target,title,description);
        } finally { Files.deleteIfExists(pending.toPath()); if(scoped!=null)Files.deleteIfExists(scoped.toPath()); }
    }

    private static String embeddedDriver(ZipFile zip) {
        ZipEntry entry = zip.getEntry("sys-info.html");
        if (entry == null) {
            Enumeration<? extends ZipEntry> members = zip.entries();
            for (int inspected = 0; inspected < 4096 && members.hasMoreElements(); inspected++) {
                ZipEntry member = members.nextElement();
                if (!member.isDirectory() && member.getName().endsWith("/sys-info.html")) {
                    if (entry != null) return null;
                    entry = member;
                }
            }
            if (members.hasMoreElements()) return null;
        }
        if (entry == null || entry.isDirectory() || entry.getSize() < 0 || entry.getSize() > MAX_SYS_INFO) return null;
        try (InputStream in = zip.getInputStream(entry); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            copy(in, bytes, MAX_SYS_INFO);
            Matcher match = SYSTEM_DRIVER.matcher(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
            if (!match.find()) return null;
            String result = match.group(1);
            while (match.find()) if (!result.equals(match.group(1))) return null;
            return result;
        } catch (IOException ignored) { return null; }
    }

    private static File sidecar(File zip) {
        return new File(zip.getParentFile(), zip.getName() + ".properties");
    }

    private static Entry readEntry(String driver, LocalDate date, LocalDateTime captured, File zip) {
        File propertiesFile = sidecar(zip);
        Properties metadata = new Properties();
        if (propertiesFile.isFile() && propertiesFile.length() <= 16384) {
            try (InputStream in = new FileInputStream(propertiesFile); ByteArrayOutputStream data = new ByteArrayOutputStream()) {
                copy(in, data, 16384);
                metadata.load(new ByteArrayInputStream(data.toByteArray()));
            } catch (IOException | IllegalArgumentException ignored) { metadata.clear(); }
        }
        return new Entry(driver, date, captured, zip, metadata.getProperty("title"), metadata.getProperty("description"));
    }

    synchronized Entry updateMetadata(Entry entry, String title, String description) throws IOException {
        title=cleanTitle(title);description=cleanDescription(description);
        validateMetadata(title,description);
        if(backend!=null)return backend.updateMetadata(entry,title,description);
        if (!entry.zip.isFile()) throw new IOException("This backup no longer exists");
        writeMetadata(entry.zip,title,description);
        return new Entry(entry.driver,entry.date,entry.captured,entry.zip,title,description);
    }

    /** Atomic protected record mutation: null metadata or corrections leave that field unchanged. */
    synchronized Entry updateDetails(Entry entry,String title,String description,byte[] corrections)throws IOException {
        if(backend==null)throw new IOException("Protected repository required");
        if(description!=null){title=cleanTitle(title);description=cleanDescription(description);validateMetadata(title,description);}
        return backend.updateDetails(entry,title,description,corrections);
    }

    private static String cleanTitle(String title) {
        return title==null?"":title.trim().replace((char)10,' ').replace((char)13,' ');
    }

    private static String cleanDescription(String description) {
        return description==null?"":description.trim();
    }

    private static void validateMetadata(String title,String description) throws IOException {
        if(title.length()>TITLE_LIMIT || description.length()>DESCRIPTION_LIMIT)
            throw new IOException("Name or description is too long");
    }

    private static void writeMetadata(File zip,String title,String description) throws IOException {
        File propertiesFile=sidecar(zip);
        File pending=File.createTempFile("metadata-", ".part",zip.getParentFile());
        try {
            Properties metadata = new Properties();
            metadata.setProperty("title", title);
            metadata.setProperty("description", description);
            try (OutputStream out = new FileOutputStream(pending)) { metadata.store(out, null); }
            Files.move(pending.toPath(), propertiesFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(pending.toPath()); }
    }

    synchronized Set<LocalDate> markedDates()throws IOException{
        if(backend==null)throw new IOException("Protected repository required");return backend.markedDates();
    }
    synchronized Set<LocalDate> setMarked(LocalDate date,boolean marked)throws IOException{
        if(backend==null)throw new IOException("Protected repository required");return backend.setMarked(date,marked);
    }
    synchronized List<Entry> entries() {
        if(backend!=null)try{return backend.entries();}catch(IOException e){throw new UncheckedIOException("Protected archive unavailable",e);}
        List<Entry> entries = new ArrayList<>();
        for (File driver : files(root)) {
            if (!driver.isDirectory() || !validDriver(driver.getName())) continue;
            for (File day : files(driver)) {
                if (!day.isDirectory()) continue;
                for (File zip : files(day)) {
                    if (!zip.isFile() || !zip.getName().matches("[0-9]{14}-[a-f0-9-]{36}\\.zip")) continue;
                    try {
                        entries.add(readEntry(driver.getName(), LocalDate.parse(day.getName()),
                            LocalDateTime.parse(zip.getName().substring(0, 14), STORAGE_TIME), zip));
                    } catch (DateTimeException ignored) { }
                }
            }
        }
        entries.sort(Comparator.comparing((Entry e) -> e.date).thenComparing(e -> e.captured)
            .thenComparing(e -> e.zip.getName()).reversed());
        return entries;
    }

    synchronized List<Entry> entries(LocalDate fromInclusive, LocalDate throughInclusive) {
        List<Entry> result = entries();
        result.removeIf(entry -> entry.date.isBefore(fromInclusive) || entry.date.isAfter(throughInclusive));
        return result;
    }

    synchronized void delete(List<Entry> entries) throws IOException {
        if(backend!=null){backend.delete(entries);return;}
        for (Entry e : entries) {
            Files.delete(e.zip.toPath());
            Files.deleteIfExists(sidecar(e.zip).toPath());
            for(String suffix:new String[]{".times",".times.new",".times.bak",".odometer",".odometer.new",".odometer.bak",".corrections",".corrections.new",".corrections.bak"})
                Files.deleteIfExists(new File(e.zip.getParentFile(),e.zip.getName()+suffix).toPath());
        }
    }

    synchronized boolean clearData()throws IOException{
        if(backend==null)throw new IOException("Protected repository required");
        return backend.clearData();
    }

    synchronized void export(List<Entry> entries, Scope scope, OutputStream output) throws IOException {
        if(scope==Scope.ALL)throw new IOException("Full export requires Debug Mode");
        if(backend!=null)backend.export(entries,scope,output,false,aggressive.getAsBoolean());else exportInternal(entries,scope,output,false);
    }

    synchronized void exportDiagnostic(List<Entry> entries,OutputStream output) throws IOException {
        if(backend!=null)backend.export(entries,Scope.ALL,output,true,false);else exportInternal(entries,Scope.ALL,output,true);
    }

    InputStream openZip(Entry entry)throws IOException{return backend!=null?backend.openZip(entry):new FileInputStream(entry.zip);}
    byte[] readSidecar(Entry entry,String kind)throws IOException {
        if(backend!=null)return backend.readSidecar(entry,kind);
        File file=new File(entry.zip.getParentFile(),entry.zip.getName()+"."+kind);
        if(!file.isFile())return null;
        try(InputStream in=new FileInputStream(file);ByteArrayOutputStream out=new ByteArrayOutputStream()){copy(in,out,65536);return out.toByteArray();}
    }
    void writeSidecar(Entry entry,String kind,byte[] value)throws IOException {
        if(backend==null)throw new IOException("Protected repository required");
        backend.writeSidecar(entry,kind,value);
    }
    void writeSidecars(Entry entry,Map<String,byte[]> values)throws IOException {
        if(backend==null)throw new IOException("Protected repository required");
        backend.writeSidecars(entry,values);
    }
    synchronized DebugImportResult importDebugArchive(InputStream input)throws IOException {
        return importDebugArchive(input,false);
    }
    synchronized DebugImportResult importDebugArchive(InputStream input,boolean restoreCustom)throws IOException {
        if(backend==null)throw new IOException("Protected repository required");return backend.importDebugArchive(input,restoreCustom);
    }
    String prepareExport(List<Entry> entries,Scope scope)throws IOException {
        if(backend==null)throw new IOException("Protected repository required");return backend.prepareExport(entries,scope,aggressive.getAsBoolean());
    }
    InputStream openPrepared(String token)throws IOException {
        if(backend==null)throw new IOException("Protected repository required");return backend.openPrepared(token);
    }
    void discardPrepared(String token){if(backend!=null)backend.discardPrepared(token);}
    private void exportInternal(List<Entry> entries,Scope scope,OutputStream output,boolean full) throws IOException {
        if (entries.isEmpty()) throw new IOException("No stored logs");
        if (scope.isSingleZip()) {
            if (entries.size() != 1) throw new IOException("Select one log");
            LogExportFilter.write(entries.get(0).zip,output,entries.get(0).date);
            return;
        }
        try (GZIPOutputStream gzip = new GZIPOutputStream(output)) {
            Set<String> names = new HashSet<>();
            for (Entry e : entries) {
                String base = filename(e.driver, e.date, Scope.DAILY, e.captured);
                String name = base;
                for (int n = 2; !names.add(name); n++) name = base.replace(".zip", "_" + n + ".zip");
                File payload=e.zip;
                if(!full)payload=File.createTempFile("filtered-export-", ".part",root);
                try {
                    if(!full)try(OutputStream out=new FileOutputStream(payload)){LogExportFilter.write(e.zip,out,e.date);}
                    writeTarMember(gzip,name,payload,e.zip.lastModified());
                } finally {
                    if(!full)Files.deleteIfExists(payload.toPath());
                }
            }
            gzip.write(new byte[1024]);
        }
    }

    private static void writeTarMember(OutputStream gzip,String name,File payload,long modified) throws IOException {
        long size = payload.length();
        try(InputStream in=new FileInputStream(payload)){writeTarMember(gzip,name,in,size,modified);}
    }
    static void writeTarMember(OutputStream gzip,String name,InputStream in,long size,long modified)throws IOException {
        byte[] header = new byte[512];
        ascii(header, 0, name);
        octal(header, 100, 8, 0600);
        octal(header, 108, 8, 0);
        octal(header, 116, 8, 0);
        octal(header, 124, 12, size);
        octal(header, 136, 12, Math.max(0, modified / 1000));
        Arrays.fill(header, 148, 156, (byte) ' ');
        header[156] = '0';
        ascii(header, 257, "ustar");
        ascii(header, 263, "00");
        int checksum = 0;
        for (byte b : header) checksum += b & 255;
        ascii(header, 148, String.format(Locale.ROOT, "%06o", checksum));
        header[154] = 0;
        gzip.write(header);
        if (copy(in, gzip, size) != size) throw new IOException("Log changed");
        gzip.write(new byte[(int) ((512 - size % 512) % 512)]);
    }

    private static File[] files(File folder) {
        File[] values = folder.listFiles();
        return values == null ? new File[0] : values;
    }

    private static long copy(InputStream in, OutputStream out, long limit) throws IOException {
        byte[] buffer = new byte[32768];
        long total = 0;
        for (int n; (n = in.read(buffer)) != -1;) {
            total += n;
            if (total > limit) throw new IOException("Storage limit exceeded");
            out.write(buffer, 0, n);
        }
        return total;
    }

    private static void octal(byte[] bytes, int at, int length, long value) {
        ascii(bytes, at, String.format(Locale.ROOT, "%0" + (length - 1) + "o", value));
    }

    private static void ascii(byte[] bytes, int at, String value) {
        byte[] source = value.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(source, 0, bytes, at, source.length);
    }
}
