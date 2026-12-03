package studio.commerce;

import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.LocalTransactionState;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.client.producer.TransactionListener;
import org.apache.rocketmq.client.producer.TransactionMQProducer;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageExt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class OrderBroker implements TransactionListener {
    private static final Logger log = LoggerFactory.getLogger(OrderBroker.class);
    private static final int[] LEVEL_SECONDS = {1,5,10,30,60,120,180,240,300,360,420,480,540,600,1200,1800,3600,7200};
    private final OrderLedger ledger;
    private final boolean enabled;
    private final String nameserver;
    private final String group;
    private final String orderTopic;
    private final String expiryTopic;
    private TransactionMQProducer orders;
    private DefaultMQProducer expiries;
    private DefaultMQPushConsumer orderConsumer;
    private DefaultMQPushConsumer expiryConsumer;
    private volatile boolean ready;

    OrderBroker(OrderLedger ledger, Environment env) {
        this.ledger = ledger;
        enabled = env.getProperty("SONORA_MQ_ENABLED", Boolean.class, true);
        nameserver = env.getProperty("SONORA_MQ_NAMESERVER","127.0.0.1:9876");
        group = env.getProperty("SONORA_MQ_GROUP_PREFIX","Sonora");
        orderTopic = env.getProperty("SONORA_ORDER_TX_TOPIC","SonoraOrderTx");
        expiryTopic = env.getProperty("SONORA_ORDER_EXPIRY_TOPIC","SonoraOrderExpiry");
    }

    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(initialDelay=15000,fixedDelay=15000)
    public synchronized void connect() {
        if (!enabled || ready) return;
        try {
            orders = new TransactionMQProducer(group+"TxProducer");
            orders.setNamesrvAddr(nameserver);
            orders.setTransactionListener(this);
            orders.start();
            expiries = new DefaultMQProducer(group+"ExpiryProducer");
            expiries.setNamesrvAddr(nameserver);
            expiries.start();
            orderConsumer = consumer("OrderConsumer",orderTopic,ledger::consume);
            orderConsumer.start();
            expiryConsumer = consumer("ExpiryConsumer",expiryTopic,this::receiveExpiry);
            expiryConsumer.start();
            ready = true;
            log.info("RocketMQ order clients started for {} and {}", orderTopic,expiryTopic);
        } catch (Exception ex) {
            log.warn("RocketMQ client initialization failed, will retry",ex);
            stop();
        }
    }

    private DefaultMQPushConsumer consumer(String suffix,String topic,Consumer<String> handler) throws Exception {
        DefaultMQPushConsumer client = new DefaultMQPushConsumer(group+suffix);
        client.setNamesrvAddr(nameserver);
        client.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        client.setConsumeThreadMin(2);
        client.setConsumeThreadMax(8);
        client.subscribe(topic,"*");
        client.registerMessageListener((MessageListenerConcurrently)(messages, context) -> {
            for (MessageExt msg : messages) {
                try {
                    handler.accept(requestId(msg));
                } catch (RuntimeException ex) {
                    log.warn("Consumption of {} request {} will be retried",topic,msg.getKeys(),ex);
                    return ConsumeConcurrentlyStatus.RECONSUME_LATER;
                }
            }
            return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
        });
        return client;
    }

    private static String requestId(Message msg) {
        return new String(msg.getBody(),StandardCharsets.US_ASCII);
    }

    private static Message message(String topic,String id) {
        return new Message(topic,"Order",id,id.getBytes(StandardCharsets.US_ASCII));
    }

    @Override
    public LocalTransactionState executeLocalTransaction(Message msg,Object arg) {
        try {
            return brokerState(ledger.localCommit(requestId(msg)));
        } catch (RuntimeException ex) {
            log.warn("Cannot commit order intent {}",msg.getKeys(),ex);
            return LocalTransactionState.UNKNOW;
        }
    }

    @Override
    public LocalTransactionState checkLocalTransaction(MessageExt msg) {
        try {
            var intent = ledger.intent(requestId(msg),false);
            var state = brokerState(intent == null ? "MISSING" : intent.phase());
            log.info("RocketMQ transaction check request={} state={}",msg.getKeys(),state);
            return state;
        } catch (RuntimeException ex) {
            log.warn("Cannot check order intent {}",msg.getKeys(),ex);
            return LocalTransactionState.UNKNOW;
        }
    }

    private static LocalTransactionState brokerState(String phase) {
        return switch (phase) {
            case "READY","DONE" -> LocalTransactionState.COMMIT_MESSAGE;
            case "MISSING","REJECTED" -> LocalTransactionState.ROLLBACK_MESSAGE;
            default -> LocalTransactionState.UNKNOW;
        };
    }

    void sendOrder(String id) throws Exception {
        if (!enabled) {
            ledger.localCommit(id);
            ledger.consume(id);
            return;
        }
        if (!ready) throw new IllegalStateException("RocketMQ 客户端尚未就绪");
        var result = orders.sendMessageInTransaction(message(orderTopic,id),null);
        if (result.getSendStatus()!=SendStatus.SEND_OK || result.getLocalTransactionState()!=LocalTransactionState.COMMIT_MESSAGE)
            throw new IllegalStateException("事务消息提交结果待回查");
    }

    private void receiveExpiry(String id) {
        try {
            dispatchExpiry(id,OrderLedger.CloseSource.DELAY);
        } catch (Exception ex) {
            throw new IllegalStateException("到期消息处理失败",ex);
        }
    }

    boolean dispatchExpiry(String id) throws Exception {
        return dispatchExpiry(id,OrderLedger.CloseSource.OUTBOX);
    }

    private boolean dispatchExpiry(String id, OrderLedger.CloseSource source) throws Exception {
        long remaining = ledger.remainingMillis(id);
        if (remaining==0) {
            ledger.closeDue(id,source);
            return true;
        }
        if (!enabled) return false;
        if (!ready) throw new IllegalStateException("RocketMQ 客户端尚未就绪");
        int level = 1;
        // Pick the largest delay which fits the remaining time, allowing a
        // subsecond handoff. An early delivery schedules the remaining interval.
        while (level<LEVEL_SECONDS.length && LEVEL_SECONDS[level]*1000L<remaining+1000) level++;
        Message msg = message(expiryTopic,id);
        msg.setDelayTimeLevel(level);
        if (expiries.send(msg).getSendStatus()!=SendStatus.SEND_OK)
            throw new IllegalStateException("延迟消息未确认");
        return true;
    }

    @PreDestroy
    public synchronized void stop() {
        ready = false;
        if (expiryConsumer!=null) expiryConsumer.shutdown();
        if (orderConsumer!=null) orderConsumer.shutdown();
        if (expiries!=null) expiries.shutdown();
        if (orders!=null) orders.shutdown();
    }
}
