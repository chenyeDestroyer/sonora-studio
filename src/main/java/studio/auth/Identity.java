package studio.auth;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public final class Identity {
    static final String KEY = Identity.class.getName();
    private Identity() {}
    public static long user(HttpServletRequest request) {
        if (request.getAttribute(KEY) instanceof Long id) return id;
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
    }
}
