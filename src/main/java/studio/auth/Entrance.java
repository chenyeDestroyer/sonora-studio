package studio.auth;

import java.io.IOException;
import java.time.Duration;
import com.github.benmanes.caffeine.cache.*;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
public class Entrance extends OncePerRequestFilter {
    private final StringRedisTemplate redis;
    private final int routeRate;
    private final int hotRate;
    private final Cache<String,Bucket> buckets = Caffeine.newBuilder().maximumSize(60000)
            .expireAfterAccess(Duration.ofMinutes(2)).build();
    Entrance(StringRedisTemplate redis,
             @Value("${SONORA_ROUTE_RATE:200}") int routeRate,@Value("${SONORA_HOT_RATE:5000}") int hotRate) {
        this.redis=redis; this.routeRate=routeRate; this.hotRate=hotRate;
    }
    private static final class Bucket {
        final int rate,capacity;
        double available;
        long last = System.nanoTime();
        Bucket(int rate) { this.rate=rate; capacity=rate*2; available=capacity; }
        synchronized boolean take() {
            long now=System.nanoTime();
            available=Math.min(capacity,available+(now-last)*1e-9*rate);
            last=now;
            if (available<1) return false;
            available-=1;
            return true;
        }
    }
    private void reject(HttpServletResponse res,int code,String message) throws IOException {
        res.setStatus(code); res.setContentType("application/json;charset=UTF-8");
        if (code==429) res.setHeader("Retry-After","10");
        res.getWriter().write("{\"message\":\""+message+"\"}");
    }
    @Override protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain)
            throws IOException,ServletException {
        String path=req.getServletPath();
        if (!path.startsWith("/api/")) { chain.doFilter(req,res); return; }
        boolean catalog=req.getMethod().equals("GET") && path.startsWith("/api/activities");
        boolean auth=path.equals("/api/auth/register") || path.equals("/api/auth/login");
        boolean purchasing=req.getMethod().equals("POST") && path.startsWith("/api/activities/");
        String group=catalog?"catalog":auth?"auth":purchasing?"purchase":"account";
        int rate=catalog?hotRate:auth?Math.min(20,routeRate):routeRate;
        if (!buckets.get(group+"|"+req.getRemoteAddr(),key->new Bucket(rate)).take()) {
            reject(res,429,"入口请求过快"); return;
        }
        if (!catalog && !auth && !(req.getMethod().equals("GET") && path.equals("/api/works/models")) && !path.startsWith("/api/admin/")) {
            String header=req.getHeader("Authorization");
            if(header==null || !header.matches("Bearer [A-Za-z0-9_-]{43}")) { reject(res,401,"需要登录"); return; }
            try {
                String id=redis.opsForValue().get(Accounts.sessionKey(header.substring(7)));
                if(id==null) { reject(res,401,"登录已过期"); return; }
                req.setAttribute(Identity.KEY,Long.parseLong(id));
            } catch(org.springframework.dao.DataAccessException ex) { reject(res,503,"身份或限流服务暂不可用"); return; }
        }
        chain.doFilter(req,res);
    }
}
