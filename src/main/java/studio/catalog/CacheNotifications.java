package studio.catalog;
import java.nio.charset.StandardCharsets;
import org.springframework.context.annotation.*;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.*;

@Configuration
public class CacheNotifications {
    @Bean RedisMessageListenerContainer catalogListener(RedisConnectionFactory factory,Catalog catalog){
        var listener=new RedisMessageListenerContainer();
        listener.setConnectionFactory(factory);
        listener.addMessageListener((message,pattern)->catalog.invalidated(Long.parseLong(
            new String(message.getBody(), StandardCharsets.UTF_8))),new ChannelTopic("sonora:catalog:changed"));
        return listener;
    }
}
