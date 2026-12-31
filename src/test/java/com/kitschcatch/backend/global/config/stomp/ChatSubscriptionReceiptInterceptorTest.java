// 채팅 구독 확인 응답의 세션 격리와 미등록·실패·기존 클라이언트 처리 규칙을 검증한다.
package com.kitschcatch.backend.global.config.stomp;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.Message;
import org.springframework.messaging.simp.broker.SimpleBrokerMessageHandler;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ExecutorSubscribableChannel;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.messaging.support.MessageHeaderAccessor;

class ChatSubscriptionReceiptInterceptorTest {
    private final ChatSubscriptionReceiptInterceptor interceptor = new ChatSubscriptionReceiptInterceptor();
    private final ExecutorSubscribableChannel inbound = new ExecutorSubscribableChannel();
    private final ExecutorSubscribableChannel outbound = new ExecutorSubscribableChannel();
    private final SimpleBrokerMessageHandler broker = new SimpleBrokerMessageHandler(
        inbound, outbound, new ExecutorSubscribableChannel(), List.of("/sub"));
    private final List<Message<?>> sent = new ArrayList<>();

    ChatSubscriptionReceiptInterceptorTest() {
        outbound.subscribe(sent::add);
    }

    @Test
    void onlyConfirmsTheRegisteredSessionAndSubscription() {
        var request = subscribe("current", "room", "ready");
        broker.getSubscriptionRegistry().registerSubscription(request);
        interceptor.afterMessageHandled(subscribe("other", "room", "ready"), inbound, broker, null);
        interceptor.afterMessageHandled(subscribe("current", "missing", "ready"), inbound, broker, null);
        interceptor.afterMessageHandled(request, inbound, broker, new IllegalStateException());
        interceptor.afterMessageHandled(request, inbound, message -> {}, null);
        assertThat(sent).isEmpty();

        interceptor.afterMessageHandled(request, inbound, broker, null);
        assertThat(sent).hasSize(1);
        var response = MessageHeaderAccessor.getAccessor(sent.getFirst(), StompHeaderAccessor.class);
        assertThat(response.getCommand()).isEqualTo(StompCommand.RECEIPT);
        assertThat(response.getSessionId()).isEqualTo("current");
        assertThat(response.getReceiptId()).isEqualTo("ready");
    }

    @Test
    void subscriptionWithoutReceiptDoesNotReceiveExtraFrames() {
        var legacy = subscribe("legacy", "room", null);
        broker.getSubscriptionRegistry().registerSubscription(legacy);
        interceptor.afterMessageHandled(legacy, inbound, broker, null);
        assertThat(sent).isEmpty();
    }

    private Message<byte[]> subscribe(String session, String id, String receipt) {
        var headers = StompHeaderAccessor.create(StompCommand.SUBSCRIBE);
        headers.setSessionId(session);
        headers.setSubscriptionId(id);
        headers.setDestination("/sub/chat-rooms/1");
        if (receipt != null) headers.setReceipt(receipt);
        return MessageBuilder.createMessage(new byte[0], headers.getMessageHeaders());
    }
}
