package studio.media;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
class MediaWorker {
    private static final Logger LOG = LoggerFactory.getLogger(MediaWorker.class);
    private static final Duration TIMEOUT = Duration.ofMinutes(15);
    private final WorkStore store;
    private final Path root;
    private final Path script;
    private final String python;
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "media-inference");
        thread.setDaemon(true);
        return thread;
    });

    MediaWorker(WorkStore store, @Value("${sonora.media.storage:data/works}") String storage,
                @Value("${sonora.media.script:media/worker.py}") String script,
                @Value("${sonora.media.python:}") String configuredPython) {
        this.store = store;
        this.root = Path.of(storage).toAbsolutePath().normalize();
        this.script = Path.of(script).toAbsolutePath().normalize();
        this.python = configuredPython.isBlank() ? "python" : configuredPython;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        executor.scheduleWithFixedDelay(this::poll, 1, 1, TimeUnit.SECONDS);
    }

    private void poll() {
        try {
            var job = store.claim();
            if (job != null) run(job);
        } catch (Exception e) {
            LOG.error("Media queue iteration failed", e);
        }
    }

    Path path(String id, String attempt, String kind) {
        return root.resolve(id).resolve(attempt + ("IMAGE".equals(kind) ? ".png" : ".wav"));
    }

    private void run(WorkStore.Job job) throws IOException {
        Path output = path(job.id(), job.attempt(), job.kind());
        Path log = output.resolveSibling(job.attempt() + ".log");
        Process process = null;
        boolean keep = false;
        try {
            Files.createDirectories(output.getParent());
            ProcessBuilder builder = new ProcessBuilder(python, "-u", script.toString(), job.kind(), output.toString());
            builder.environment().put("PYTHONUTF8", "1");
            builder.environment().put("PYTHONDONTWRITEBYTECODE", "1");
            builder.environment().put("SONORA_WORK_OPTIONS", job.options().toString());
            builder.redirectErrorStream(true).redirectOutput(log.toFile());
            process = builder.start();
            try (var stdin = process.getOutputStream()) {
                stdin.write(job.prompt().getBytes(StandardCharsets.UTF_8));
            }
            long started = System.nanoTime();
            while (!process.waitFor(15, TimeUnit.SECONDS)) {
                if (!store.renew(job)) return;
                if (System.nanoTime() - started > TIMEOUT.toNanos()) throw new IOException("Inference timed out");
            }
            if (process.exitValue() != 0 || !Files.isRegularFile(output) || Files.size(output) < 45) {
                throw new IOException("Inference did not produce media");
            }
            // Leave the completed file on disk if the DB connection drops during commit.
            keep = true;
            keep = store.succeed(job);
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt(); // Leave this lease to the next worker.
        } catch (IOException e) {
            LOG.warn("Work {} failed. Inference log at {}", job.id(), log, e);
            store.fail(job);
        } finally {
            if (process != null && process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
            if (!keep) Files.deleteIfExists(output);
        }
    }

    @PreDestroy
    public void stop() {
        executor.shutdownNow();
    }
}
