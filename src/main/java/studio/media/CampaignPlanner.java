package studio.media;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

@Component
class CampaignPlanner {
    private final ObjectMapper json;
    private final String python;
    private final String script;
    private final Semaphore slots = new Semaphore(2);

    CampaignPlanner(ObjectMapper json, @Value("${sonora.planner.python:python}") String python,
                    @Value("${sonora.planner.script:media/planner.py}") String script) {
        this.json = json;
        this.python = python;
        this.script = script;
    }

    JsonNode plan(JsonNode input) {
        if (!slots.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "草案生成繁忙，请稍后重试");
        Process child = null;
        try {
            var builder = new ProcessBuilder(python, "-X", "utf8", script);
            builder.redirectError(ProcessBuilder.Redirect.INHERIT);
            child = builder.start();
            try (var stdin = child.getOutputStream()) {
                stdin.write(json.writeValueAsBytes(input));
            }
            // Drain the pipe while the child runs; a Unicode draft can exceed a Windows pipe buffer.
            final Process process = child;
            var output = new java.util.concurrent.FutureTask<byte[]>(() -> {
                try (var stream = process.getInputStream()) { return stream.readNBytes(32769); }
            });
            Thread reader = new Thread(output, "campaign-plan-output");
            reader.setDaemon(true);
            reader.start();
            if (!child.waitFor(65, TimeUnit.SECONDS)) throw new IOException("timeout");
            var bytes = output.get(2, TimeUnit.SECONDS);
            if (child.exitValue() != 0 || bytes.length > 32768) throw new IOException("invalid response");
            return json.readTree(bytes);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (IOException | java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            throw unavailable();
        } finally {
            if (child != null && child.isAlive()) child.destroyForcibly();
            slots.release();
        }
    }

    private ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "草案模型暂不可用，请检查 MiniMax 配置后重试");
    }
}
