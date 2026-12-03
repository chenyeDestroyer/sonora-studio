package studio.catalog;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
public class CatalogApi {
    private final Catalog catalog;
    private final String admin;
    private final Bestsellers bestsellers;
    CatalogApi(Catalog catalog, Bestsellers bestsellers, @Value("${sonora.admin-key}") String admin) {
        this.catalog = catalog;
        this.bestsellers = bestsellers;
        this.admin = admin;
    }
    record Rename(String title,long version){}
    @GetMapping("/activities") public List<Long> ids(){return catalog.ids();}
    @GetMapping("/activities/bestsellers")
    public Bestsellers.Ranking bestsellers() { return bestsellers.current(); }
    @GetMapping("/activities/{id}") public Catalog.Pack detail(@PathVariable long id) throws java.io.IOException {return catalog.find(id);}
    private void check(String key){
        if(admin.isEmpty() || !MessageDigest.isEqual(admin.getBytes(StandardCharsets.UTF_8),key.getBytes(StandardCharsets.UTF_8)))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
    @PutMapping("/admin/activities/{id}") public void rename(@RequestHeader(value="X-Studio-Admin",defaultValue="") String key,
          @PathVariable long id,@RequestBody Rename rename){check(key);catalog.rename(id,rename.title(),rename.version());}
    @GetMapping("/admin/cache") public Map<String,Long> stats(@RequestHeader(value="X-Studio-Admin",defaultValue="") String key){
        check(key);return Map.of("localHits",catalog.l1.sum(),"redisHits",catalog.l2.sum(),"databaseReads",catalog.sql.sum(),"bloomRejects",catalog.miss.sum());
    }
    // 定义接收数据的形状
    record CreatePack(long id, String title, int stock, int credits) {}

    @PostMapping("/admin/activities")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Long> createPack(
            @RequestHeader(value = "X-Studio-Admin", defaultValue = "") String key,
            @RequestBody CreatePack request) {

        check(key);
        catalog.publish(request.id(), request.title(), request.stock(), request.credits());
        return Map.of("id", request.id());
    }




}
