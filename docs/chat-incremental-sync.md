# 채팅방 메시지 증분 동기화

[구독 확인과 버퍼링](chat-reconnect-sync.md)은 유지한다. 기존 전체 이력 API와 응답 형식은 그대로 사용할 수 있다.
증분 API는 **메시지 추가분**을 조회한다. 이전 메시지의 읽음 상태를 다시 맞춰야 할 때는 전체 이력을 조회한다.

## 호출 순서

1. 채팅방과 로그인 계정별로 마지막 동기화 완료 ID를 보관한다. 캐시가 비어 있으면 0부터 시작한다.
2. 구독 RECEIPT를 확인한 후 `GET /api/chat-rooms/42/messages/sync?afterMessageId=100&size=50`을 호출한다.
   afterMessageId 기본값은 0, size 기본값은 100이고 1~100까지 허용한다. 첫 요청에는 throughMessageId를 보내지 않는다.
3. 응답의 data.messages는 ID 오름차순이다. 첫 요청 시점에 해당 방에서 조회 가능한 최대 ID가 throughMessageId다.
   예를 들어 nextAfterMessageId가 172, throughMessageId가 205, hasNext가 true라면 다음 요청은
   `GET /api/chat-rooms/42/messages/sync?afterMessageId=172&throughMessageId=205&size=50`이다.
   다른 방도 같은 시퀀스를 사용하므로 ID 간격으로 페이지 종료를 판단하지 않는다.
4. hasNext가 false가 될 때까지 페이지를 순차적으로 받아 임시 저장한다. 새 메시지가 없으면 빈 목록과 기존 커서가 반환된다.
   빈 방의 두 ID는 0이다. 새 동기화를 시작할 때는 이전 상한을 다시 보내지 않는다.
5. 마지막 페이지까지 성공한 경우에만 기존 목록, 조회 결과, 실시간 버퍼를 messageId로 병합한다.
   createdAt과 messageId 순서로 표시하고 목록과 throughMessageId를 함께 저장한다.
   버퍼의 더 큰 ID는 커서를 전진시키지 않는다. 다음 접속에서 다시 받은 메시지는 ID로 중복 제거한다.

한 페이지라도 실패하거나 재접속하면 이전 시도의 응답을 무시하고 마지막 완료 ID에서 재시작한다.
다른 방의 ID, 사라진 ID, 역전된 범위 등은 HTTP 400 CHAT_009로 거절한다. 버퍼를 유지하고
`GET /api/chat-rooms/42/messages`로 전체 이력을 한 번 복구한다. 이때 커서는 이력 중 최대 ID다.
HTTP 403 CHAT_003은 참여 권한 오류이므로 재조회하지 않는다.

## 적용 전 확인

같은 방의 모든 쓰기가 [사용자 잠금](chat-reconnect-baseline.md)을 획득한 뒤 ID를 발급해야 한다.
운영 환경에서 별도 쓰기 경로와 아래 PostgreSQL 시퀀스 설정을 확인한 후 증분 조회를 활성화한다.
증가량 1, CACHE 1, 순환 비활성화를 전제한다. 조건을 확인할 수 없으면 전체 조회를 유지한다.

```sql
SELECT seqincrement, seqcache, seqcycle
FROM pg_sequence
WHERE seqrelid = pg_get_serial_sequence('chat_messages', 'id')::regclass;
```

기존 DB에는 [인덱스 SQL](../src/main/resources/db/manual/chat_message_sync_index.sql)을 트랜잭션 블록 밖에서 실행한다.
동일 이름의 인덱스가 있으면 생성이 생략되므로 유효성과 열 순서를 확인한다.

```sql
SELECT indisvalid, pg_get_indexdef(indexrelid)
FROM pg_index
WHERE indrelid = 'chat_messages'::regclass
  AND indexrelid = 'idx_chat_messages_room_id_id'::regclass;
```

## 검증 범위

[기준 실험과 같은 명령](chat-reconnect-baseline.md#재현-방법)으로 실행한다.
로컬 PostgreSQL 14.18에서 10회 재접속마다 메시지 6건 중 기존 1건을 제외하고 3건을 두 페이지로 조회했다.
구독 직후의 중복 수신 1건을 병합했고 상한 이후 2건은 실시간으로 받아 다음 조회에서도 복구 가능한지 확인했다.
기본 페이지 크기 경계(101건), 중단 후 재시도, 다른 방의 ID, 비참여자 접근, 전체 이력 복구, 수동 인덱스 재실행도 검증한다.

별도 임시 테이블에 100개 방의 가상 메시지 10만 건을 분산한 뒤 단일 방의 ID 범위 99건을 조회했다.
EXPLAIN ANALYZE에서 복합 인덱스의 Bitmap Index Scan을 확인했다. 실제 API의 지연 시간과 전송량은 별도 측정 대상이다.
