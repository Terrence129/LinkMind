package com.linkmind.memory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import tools.jackson.databind.ObjectMapper;

/** Single local CPU worker. No network, credentials, request logging or unbounded queues. */
final class LocalInference implements AutoCloseable {
    private final ObjectMapper json;
    private final Path directory;
    private final ReentrantLock busy = new ReentrantLock();
    private Process child;
    private BufferedWriter input;
    private BufferedReader output;
    private long retryAfter;

    LocalInference(ObjectMapper json, String path) {
        this.json=json;
        directory=path.isBlank() ? null : Path.of(path).toAbsolutePath();
    }

    boolean installed() {
        return directory!=null && Files.isRegularFile(directory.resolve("inference.py"));
    }

    String vector(String text) {
        var values=run(Map.of("text",text),384);
        return values==null ? null : json.writeValueAsString(values);
    }

    double[] rank(String query,List<String> documents) {
        return run(Map.of("query",query,"documents",documents),documents.size());
    }

    private double[] run(Map<String,?> request,int size) {
        if (directory==null || !busy.tryLock()) return null;
        try {
            if (System.currentTimeMillis()<retryAfter) return null;
            if (child==null || !child.isAlive()) {
                var script=directory.resolve("inference.py");
                if (!Files.isRegularFile(script)) return null;
                var builder=new ProcessBuilder(directory.resolve(".venv/bin/python").toString(),"-I",
                        script.toString(),directory.toString());
                builder.environment().clear();
                builder.environment().put("PYTHONUTF8","1");
                child=builder.redirectError(ProcessBuilder.Redirect.DISCARD).start();
                input=child.outputWriter(StandardCharsets.UTF_8);
                output=child.inputReader(StandardCharsets.UTF_8);
            }
            var writer=input;
            var reader=output;
            var task=new FutureTask<>(()->{
                writer.write(json.writeValueAsString(request));
                writer.newLine();
                writer.flush();
                return reader.readLine();
            });
            Thread.startVirtualThread(task);
            double[] values=json.readValue(task.get(2500,TimeUnit.MILLISECONDS),double[].class);
            if (values==null || values.length!=size || !java.util.Arrays.stream(values).allMatch(Double::isFinite))
                throw new IllegalStateException("Invalid local model output");
            return values;
        } catch (Exception unavailable) {
            if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
            close();
            retryAfter=System.currentTimeMillis()+30000;
            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,"Local memory inference unavailable, using lexical retrieval");
            return null;
        } finally {
            busy.unlock();
        }
    }

    @Override public void close() {
        if (child!=null) child.destroyForcibly();
        child=null;
    }
}
