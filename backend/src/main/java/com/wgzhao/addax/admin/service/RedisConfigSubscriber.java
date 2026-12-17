package com.wgzhao.addax.admin.service;

import jakarta.annotation.PostConstruct;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.NonNull;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Component;

@Component
@AllArgsConstructor
@Slf4j
public class RedisConfigSubscriber
    implements MessageListener
{
    private static final String REDIS_CONFIG_CHANNEL = "system:config:reload";
    private final RedisMessageListenerContainer listenerContainer;
    private final DictService dictService;
    private final UserAuthStateService userAuthStateService;
    private final TaskQueueManager taskQueueManager;

    @PostConstruct
    public void subscribe()
    {
        listenerContainer.addMessageListener(this, new ChannelTopic(REDIS_CONFIG_CHANNEL));
        log.info("Subscribed to redis config reload channel {}", REDIS_CONFIG_CHANNEL);
    }

    @Override
    public void onMessage(@NonNull Message message, byte[] pattern)
    {
        String body = null;
        try {
            body = new String(message.getBody());
            log.info("Received config reload notification from redis: {}", body);
            if (body.startsWith(UserAuthStateService.AUTH_STATE_MESSAGE_PREFIX)) {
                userAuthStateService.invalidate(
                    body.substring(UserAuthStateService.AUTH_STATE_MESSAGE_PREFIX.length()));
                return;
            }
            // Every config reload may carry a type-mapping edit; dropping the cached mapping on
            // each event is cheap and keeps the nodes consistent without another channel.
            dictService.invalidateHiveTypeMapping();
            taskQueueManager.refreshConcurrencyConfig();
        }
        catch (Exception e) {
            log.error("Failed to handle config reload message, payload={}", body, e);
        }
    }
}
