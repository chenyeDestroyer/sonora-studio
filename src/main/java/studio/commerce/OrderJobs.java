package studio.commerce;

import com.xxl.job.core.handler.annotation.XxlJob;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class OrderJobs {
    private static final Logger log = LoggerFactory.getLogger(OrderJobs.class);
    private final OrderLedger ledger;
    private final OrderBroker broker;
    private final boolean localScheduler;

    OrderJobs(OrderLedger ledger,OrderBroker broker,@Value("${SONORA_COMMERCE_SCHEDULER:true}") boolean localScheduler) {
        this.ledger = ledger;
        this.broker = broker;
        this.localScheduler = localScheduler;
    }

    void send(String requestId) {
        var action = ledger.claimSend(requestId);
        if (action == OrderLedger.SendAction.NONE) return;
        if (action == OrderLedger.SendAction.RECOVER) {
            ledger.recoverCommitted(requestId);
            return;
        }
        try {
            broker.sendOrder(requestId);
        } catch (Exception ex) {
            log.warn("Order request {} retained for retry",requestId,ex);
        }
    }

    @Scheduled(initialDelay=1000,fixedDelayString="${SONORA_OUTBOX_POLL_MS:1000}")
    public void dispatch() {
        for (var e : ledger.dueEvents()) {
            try {
                if (!ledger.claimEvent(e.id())) continue;
                if ("EXPIRY".equals(e.kind())) {
                    if (broker.dispatchExpiry(e.requestId())) ledger.completeEvent(e.id());
                } else {
                    ledger.release(e);
                }
            } catch (Exception ex) {
                log.warn("Order outbox {} request {} retained for retry",e.id(),e.requestId(),ex);
            }
        }
    }

    @Scheduled(initialDelay=3000,fixedDelayString="${SONORA_RECONCILE_MS:3000}")
    public void localTick() {
        if (localScheduler) reconcile();
    }

    @XxlJob("sonoraOrderReconcile")
    public void reconcile() {
        sweep(ledger.staleRequests(),this::send);
        sweep(ledger.overdueOrders(),id -> ledger.closeDue(id,OrderLedger.CloseSource.SCAN));
        dispatch();
    }

    private static void sweep(Iterable<String> ids, Consumer<String> action) {
        for (String id : ids) {
            try {
                action.accept(id);
            } catch (RuntimeException ex) {
                log.warn("Reconciliation of {} failed",id,ex);
            }
        }
    }
}
