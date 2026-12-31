// 테스트 클라이언트가 연결별로 실시간 메시지를 보관하고 전체 이력과 병합하는 규칙을 구현한다.
package com.kitschcatch.backend.domain.chat;

import com.kitschcatch.backend.domain.chat.dto.ChatMessageResponse;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class ChatSyncClient {
    private final Map<Long, ChatMessageResponse> visible = new HashMap<>();
    private final Map<Long, ChatMessageResponse> pending = new HashMap<>();
    private int generation;
    private boolean syncing;

    synchronized int reconnect() {
        pending.clear();
        syncing = true;
        return ++generation;
    }

    synchronized void receive(int connection, ChatMessageResponse message) {
        if (connection != generation) return;
        var target = syncing ? pending : visible;
        target.putIfAbsent(message.messageId(), message);
    }

    synchronized void complete(int connection, List<ChatMessageResponse> history) {
        if (connection != generation || !syncing) return;
        visible.clear();
        history.forEach(message -> visible.put(message.messageId(), message));
        // 중복 수신된 실시간 메시지가 이력의 최신 읽음 상태를 덮어쓰지 않게 한다.
        pending.forEach(visible::putIfAbsent);
        pending.clear();
        syncing = false;
    }

    synchronized List<Long> ids() {
        return visible.values().stream()
            .sorted(Comparator.comparing(ChatMessageResponse::createdAt).thenComparing(ChatMessageResponse::messageId))
            .map(ChatMessageResponse::messageId).toList();
    }
}
