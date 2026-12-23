package com.linkmind.finance.data.evidence;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.text.PDFTextStripper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/** Only bytes cross the pipe. Isolate PDF stream expansion, font work and parser failures from the service. */
final class PdfPages {
    private PdfPages() {}
    private static final Semaphore WORKERS = new Semaphore(2);
    private static final int TEXT_LIMIT = 4 * 1024 * 1024;
    private static final int PAGE_LIMIT = 800;

    static List<String> read(byte[] input) throws Exception {
        if (!WORKERS.tryAcquire()) throw new IOException();
        Process process=null;
        try {
            var command=new ArrayList<>(List.of(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                    "-Xmx128m","-XX:MaxMetaspaceSize=64m","-XX:ActiveProcessorCount=1","-XX:+ExitOnOutOfMemoryError",
                    "-XX:-UsePerfData","-Djava.awt.headless=true","-Duser.home=/dev/null","-Djava.io.tmpdir=/dev/null",
                    "-Dpdfbox.fontcache=/dev/null","-Dloader.main="+PdfPages.class.getName(),
                    "-cp",System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"))));
            var location=PdfPages.class.getResource("PdfPages.class");
            command.add(location!=null && location.toString().contains("BOOT-INF/classes")
                    ? "org.springframework.boot.loader.launch.PropertiesLauncher" : PdfPages.class.getName());
            var builder=new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().clear();
            var worker=process=builder.start();
            var parse=new FutureTask<List<String>>(() -> {
                try (var out=worker.getOutputStream()) { out.write(input); }
                try (var in=new DataInputStream(worker.getInputStream())) {
                    int count=in.readInt(), remaining=TEXT_LIMIT;
                    if (count<=0 || count>PAGE_LIMIT) throw new IOException();
                    var pages=new ArrayList<String>();
                    for (int p=0;p<count;p++) {
                        int size=in.readInt();
                        if (size<0 || size>remaining) throw new IOException();
                        byte[] bytes=new byte[size];
                        in.readFully(bytes);
                        remaining-=size;
                        pages.add(new String(bytes,StandardCharsets.UTF_8));
                    }
                    if (worker.waitFor()!=0) throw new IOException();
                    return pages;
                }
            });
            Thread.startVirtualThread(parse);
            return parse.get(12, TimeUnit.SECONDS);
        } finally {
            if (process!=null && process.isAlive()) process.destroyForcibly();
            WORKERS.release();
        }
    }

    /** No paths, network clients, rendering, forms, scripts, attachments or external file specifications. */
    public static void main(String[] args) throws IOException {
        if (args.length!=0) throw new IOException();
        var pipe=System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        byte[] data=System.in.readNBytes(FilingImport.LIMIT+1);
        if (data.length>FilingImport.LIMIT) throw new IOException();
        try (var doc=Loader.loadPDF(data); var out=new DataOutputStream(pipe)) {
            int count=doc.getNumberOfPages();
            var catalog=doc.getDocumentCatalog().getCOSObject();
            if (count<1 || count>PAGE_LIMIT || doc.isEncrypted() || catalog.containsKey(COSName.OPEN_ACTION)
                    || catalog.containsKey(COSName.AA) || catalog.containsKey(COSName.ACRO_FORM)
                    || catalog.containsKey(COSName.NAMES)) throw new IOException();
            for (var page:doc.getPages()) {
                if (page.getCOSObject().containsKey(COSName.AA)) throw new IOException();
                var streams=page.getContentStreams();
                while (streams.hasNext()) if (streams.next().getCOSObject().containsKey(COSName.F)) throw new IOException();
            }
            var strip=new PDFTextStripper();
            strip.setSortByPosition(true);
            strip.setPageEnd("\f");
            strip.setLineSeparator("\n");
            String[] pages=strip.getText(doc).split("\f",-1);
            if (pages.length!=count+1) throw new IOException();
            out.writeInt(count);
            int remaining=TEXT_LIMIT;
            for (int p=0;p<count;p++) {
                byte[] bytes=pages[p].getBytes(StandardCharsets.UTF_8);
                remaining-=bytes.length;
                if (remaining<0) throw new IOException();
                out.writeInt(bytes.length);
                out.write(bytes);
            }
        }
    }
}
