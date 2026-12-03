package studio.media;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.file.Files;
import java.util.List;

import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import studio.auth.Identity;

@RestController
@RequestMapping("/api/works")
public class WorksController {
    private final WorkStore store;
    private final MediaWorker worker;

    public WorksController(WorkStore store, MediaWorker worker) {
        this.store = store;
        this.worker = worker;
    }

    @GetMapping("/models")
    public java.util.Map<String, List<String>> models() {
        return java.util.Map.of("IMAGE", ApiModels.forKind("IMAGE"), "AUDIO", ApiModels.forKind("AUDIO"));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public WorkStore.Work create(HttpServletRequest request, @RequestBody WorkStore.Request body) {
        return store.create(Identity.user(request), body);
    }

    @GetMapping
    public List<WorkStore.Work> list(HttpServletRequest request) {
        return store.list(Identity.user(request));
    }

    @GetMapping("/{id}/file")
    public ResponseEntity<Resource> file(HttpServletRequest request, @PathVariable String id) {
        var file = store.ownedFile(Identity.user(request), id);
        var path = worker.path(file.id(), file.attempt(), file.kind());
        if (!Files.isRegularFile(path)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        MediaType type = "IMAGE".equals(file.kind()) ? MediaType.IMAGE_PNG : MediaType.parseMediaType("audio/wav");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(type)
                .body(new FileSystemResource(path));
    }
}
