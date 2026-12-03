package studio.media;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

final class ApiModels {
    private ApiModels() {}

    static List<String> forKind(String kind) {
        String key = System.getenv("SONORA_MEDIA_API_KEY");
        String base = System.getenv("SONORA_MEDIA_API_BASE");
        if (key == null || key.isBlank() || base == null || base.isBlank()) return List.of();
        URI uri;
        try {
            uri = URI.create(base);
        } catch (IllegalArgumentException invalid) {
            return List.of();
        }
        boolean local = uri.getHost() != null && Set.of("127.0.0.1", "localhost", "[::1]").contains(uri.getHost());
        if (uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null || uri.getQuery() != null ||
                !("https".equals(uri.getScheme()) || (local && "http".equals(uri.getScheme())))) return List.of();
        String names = System.getenv("SONORA_API_" + kind + "_MODELS");
        if (names == null) return List.of();
        return Arrays.stream(names.split(",")).map(String::trim)
                .filter(name -> name.matches("[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}")).distinct().toList();
    }
}
