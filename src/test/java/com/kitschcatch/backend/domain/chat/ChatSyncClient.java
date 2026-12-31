// 테스트 클라이언트가 연결별로 실시간 메시지를 보관하고 전체·증분 이력과 병합하는 규칙을 구현한다.
package com.kitschcatch.backend.domain.chat;

import com.kitschcatch.backend.domain.chat.dto.ChatMessageResponse;
import com.kitschcatch.backend.domain.chat.dto.ChatMessageSyncResponse;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class ChatSyncClient {
    private final Map<Long, ChatMessageResponse> visible = new HashMap<>();
    private final Map<Long, ChatMessageResponse> pending = new HashMap<>();
    private final Map<Long, ChatMessageResponse> staged = new HashMap<>();
    private long cursor;
    private int generation;
    private boolean syncing;

    synchronized int reconnect() {
        pending.clear();
        staged.clear();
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
        cursor = history.stream().mapToLong(ChatMessageResponse::messageId).max().orElse(0);
        finish();
    }

    synchronized long cursor() {
        return cursor;
    }

    synchronized void acceptPage(int connection, ChatMessageSyncResponse page) {
        if (connection != generation || !syncing) return;
        page.messages().forEach(message -> staged.put(message.messageId(), message));
        if (page.hasNext()) return;
        visible.putAll(staged);
        staged.clear();
        cursor = page.throughMessageId();
        finish();
    }

    private void finish() {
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
