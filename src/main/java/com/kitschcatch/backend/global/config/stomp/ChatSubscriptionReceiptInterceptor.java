// SimpleBroker가 채팅 구독을 등록한 뒤 요청 세션에만 STOMP 구독 완료 응답을 보낸다.
package com.kitschcatch.backend.global.config.stomp;

import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageHandler;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.broker.SimpleBrokerMessageHandler;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ExecutorChannelInterceptor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.util.StringUtils;

final class ChatSubscriptionReceiptInterceptor implements ExecutorChannelInterceptor {
    @Override
    public void afterMessageHandled(Message<?> message, MessageChannel channel,
            MessageHandler handler, Exception failure) {
        if (failure != null || !(handler instanceof SimpleBrokerMessageHandler broker)) return;
        var request = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
        if (request == null || request.getCommand() != StompCommand.SUBSCRIBE
                || !StringUtils.hasText(request.getReceipt())
                || ChatSocketDestinations.subscriptionRoom(request.getDestination()) == null) return;

        // 중복 구독 ID 등으로 등록이 무시된 경우에도 핸들러는 정상 반환할 수 있다.
        var lookup = SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE);
        lookup.setDestination(request.getDestination());
        var probe = MessageBuilder.createMessage(new byte[0], lookup.getMessageHeaders());
        var ids = broker.getSubscriptionRegistry().findSubscriptions(probe).get(request.getSessionId());
        if (ids == null || !ids.contains(request.getSubscriptionId())) return;

        var receipt = StompHeaderAccessor.create(StompCommand.RECEIPT);
        receipt.setSessionId(request.getSessionId());
        receipt.setReceiptId(request.getReceipt());
        broker.getClientOutboundChannel().send(MessageBuilder.createMessage(new byte[0], receipt.getMessageHeaders()));
    }
}
