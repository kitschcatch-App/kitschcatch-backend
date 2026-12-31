-- 채팅방별 메시지 ID 범위 조회를 지원한다. 트랜잭션 블록 밖에서 단독 실행한다.
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_chat_messages_room_id_id
    ON chat_messages (chat_room_id, id);
