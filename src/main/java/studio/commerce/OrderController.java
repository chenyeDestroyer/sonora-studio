package studio.commerce;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import studio.auth.Identity;
import studio.auth.PurchaseWindow;

@RestController
@RequestMapping("/api")
class OrderController {
    record CreateOrder(String requestId) {}
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private final OrderLedger ledger;
    private final OrderJobs jobs;

    private final PurchaseWindow window;

    OrderController(OrderLedger ledger, OrderJobs jobs, PurchaseWindow window) {
        this.ledger = ledger;
        this.jobs = jobs;
        this.window = window;
    }

    @PostMapping("/activities/{activityId}/orders")
    ResponseEntity<OrderLedger.View> create(@PathVariable long activityId,@RequestBody CreateOrder cmd,HttpServletRequest req) {
        long user = Identity.user(req);
        String id = cmd.requestId();
        if (id==null || !ID.matcher(id).matches())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"requestId 应为 1–64 位字母、数字、短横线或下划线");
        window.check(user,activityId);
        ledger.register(id,activityId,user);
        jobs.send(id);
        var result = ledger.view(id,user);
        HttpStatus status = switch (result.status()) {
            case "REJECTED" -> HttpStatus.CONFLICT;
            case "PROCESSING" -> HttpStatus.ACCEPTED;
            default -> HttpStatus.OK;
        };
        return ResponseEntity.status(status).body(result);
    }

    @GetMapping("/orders/{id}")
    OrderLedger.View get(@PathVariable String id,HttpServletRequest req) {
        return ledger.view(id,Identity.user(req));
    }

    @GetMapping("/orders")
    List<OrderLedger.View> history(HttpServletRequest req) {
        return ledger.history(Identity.user(req));
    }

    @PostMapping("/orders/{id}/pay")
    ResponseEntity<OrderLedger.View> pay(@PathVariable String id,HttpServletRequest req) {
        var result = ledger.pay(id,Identity.user(req));
        return ResponseEntity.status("PAID".equals(result.status()) ? HttpStatus.OK : HttpStatus.CONFLICT).body(result);
    }
    @PostMapping("/orders/{id}/refund")
    OrderLedger.View refund(@PathVariable String id, HttpServletRequest req) {
        return ledger.refund(id, Identity.user(req));
    }



}
