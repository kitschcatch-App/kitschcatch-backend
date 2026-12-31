// 실제 HTTP·STOMP 재접속 공백과 PostgreSQL 사용자 잠금의 메시지 저장 순서를 검증한다.
package com.kitschcatch.backend.domain.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.kitschcatch.backend.domain.chat.dto.ChatMessageResponse;
import com.kitschcatch.backend.domain.chat.dto.ChatMessageSyncResponse;
import com.kitschcatch.backend.domain.chat.entity.ChatMessage;
import com.kitschcatch.backend.domain.chat.entity.ChatRoom;
import com.kitschcatch.backend.domain.chat.entity.MessageType;
import com.kitschcatch.backend.domain.chat.repository.ChatMessageRepository;
import com.kitschcatch.backend.domain.chat.repository.ChatRoomRepository;
import com.kitschcatch.backend.domain.chat.service.ChatMessageCommandService;
import com.kitschcatch.backend.domain.chat.service.ChatMessageService;
import com.kitschcatch.backend.domain.post.entity.*;
import com.kitschcatch.backend.domain.post.repository.PostRepository;
import com.kitschcatch.backend.domain.user.entity.AuthProvider;
import com.kitschcatch.backend.domain.user.entity.User;
import com.kitschcatch.backend.domain.user.repository.UserRepository;
import com.kitschcatch.backend.global.security.JwtTokenProvider;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.converter.SimpleMessageConverter;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.stomp.*;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@EnabledIfEnvironmentVariable(named = "CI_TEST_DB_URL", matches = "jdbc:postgresql:.*")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "spring.datasource.driver-class-name=org.postgresql.Driver", "spring.jpa.hibernate.ddl-auto=create",
    "kakao.oauth.native-app-key=test-native-app-key", "app.orders.expiration-enabled=false",
    "app.payments.recovery.enabled=false", "app.notifications.push.scan-delay=1h"
})
@DirtiesContext
class ChatReconnectPostgresTest {
    private static final String SCHEMA = "chat_" + UUID.randomUUID().toString().replace("-", "");
    private static final String URL = System.getenv("CI_TEST_DB_URL");
    private static final String USER = System.getenv().getOrDefault("CI_TEST_DB_USER", "postgres");
    private static final String PASSWORD = System.getenv().getOrDefault("CI_TEST_DB_PASSWORD", "");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        try (var connection = DriverManager.getConnection(URL, USER, PASSWORD); var sql = connection.createStatement()) {
            sql.execute("CREATE SCHEMA " + SCHEMA);
        }
        registry.add("spring.datasource.url", () -> URL);
        registry.add("spring.datasource.username", () -> USER);
        registry.add("spring.datasource.password", () -> PASSWORD);
        registry.add("spring.datasource.hikari.schema", () -> SCHEMA);
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> SCHEMA);
    }

    @AfterAll
    static void cleanSchema() throws Exception {
        try (var connection = DriverManager.getConnection(URL, USER, PASSWORD); var sql = connection.createStatement()) {
            sql.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        }
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired PostRepository posts;
    @Autowired ChatRoomRepository rooms;
    @Autowired ChatMessageRepository messages;
    @Autowired ChatMessageService chat;
    @Autowired ChatMessageCommandService images;
    @Autowired JwtTokenProvider jwt;
    @Autowired SimpMessagingTemplate broker;
    @Autowired PlatformTransactionManager transactions;
    @Autowired JsonMapper json;
    @Autowired TaskScheduler messageBrokerTaskScheduler;

    User buyer, seller;
    long room;
    RestClient http;

    @BeforeEach
    void setup() {
        buyer = user();
        seller = user();
        createRoom();
        http = RestClient.create("http://127.0.0.1:" + port);
    }

    void createRoom() {
        Post post = posts.saveAndFlush(Post.builder().user(seller).title("검증 상품").description("테스트")
            .price(12000L).productCategory(ProductCategory.GOODS).productCondition(ProductCondition.NEW)
            .productStatus(ProductStatus.ON_SALE).build());
        room = rooms.saveAndFlush(ChatRoom.create(post, buyer, seller)).getId();
    }

    private User user() {
        String id = UUID.randomUUID().toString();
        return users.saveAndFlush(User.builder().nickname("kakao-" + id).email(id + "@test.invalid")
            .authProvider(AuthProvider.KAKAO).providerUserId(id).build());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CHAT_BENCHMARK", matches = "true")
    void benchmarkReconnect() throws Exception {
        new ChatSyncBenchmark(this).run();
    }

    @RepeatedTest(value = 10, name = "이력 조회 후 구독 공백 재현 {currentRepetition}/{totalRepetitions}")
    void historyBeforeSubscriptionMissesOnlyTheGapMessage() throws Exception {
        long before;
        try (var first = new Receiver(buyer)) {
            first.subscribeAndWait();
            before = send("연결 중");
            assertThat(first.receive()).isEqualTo(before);
        }
        long offline = send("연결 종료 중");
        try (var next = new Receiver(buyer); var observer = new Receiver(seller)) {
            observer.subscribeAndWait();
            var snapshot = history();
            assertThat(snapshot).containsExactlyInAnyOrder(before, offline);
            long gap = send("조회 후 구독 전");
            assertThat(observer.receive()).isEqualTo(gap);
            next.subscribeAndWait();
            long live = send("재구독 후");
            Long received = next.receive();
            assertThat(received).isEqualTo(live);
            assertThat(next.received.poll(150, TimeUnit.MILLISECONDS)).isNull();

            var stored = storedIds();
            assertThat(stored).containsExactly(before, offline, gap, live);
            assertThat(stored.stream().filter(id -> !snapshot.contains(id) && !id.equals(received)))
                .containsExactly(gap);
            assertThat(history()).containsExactlyInAnyOrderElementsOf(stored);
        }
    }

    @Test
    void subscriptionBeforeHistoryDeliversTheOverlapThroughBothChannels() throws Exception {
        try (var receiver = new Receiver(buyer)) {
            receiver.subscribeWithReceipt(message -> {});
            long overlap = send("구독 후 조회 전");
            assertThat(history()).containsExactly(overlap);
            assertThat(receiver.receive()).isEqualTo(overlap);
            assertThat(storedIds()).containsExactly(overlap);
        }
    }

    @RepeatedTest(value = 10, name = "구독 확인 후 이력 병합 {currentRepetition}/{totalRepetitions}")
    void reconnectMergesHistoryAndBufferedMessagesExactlyOnce() throws Exception {
        var client = new ChatSyncClient();
        int initial = client.reconnect();
        try (var first = new Receiver(buyer)) {
            first.subscribeWithReceipt(message -> client.receive(initial, message));
            client.complete(initial, fullHistory());
            long before = send("연결 중");
            assertThat(first.receive()).isEqualTo(before);
            assertThat(client.ids()).containsExactly(before);
        }
        send("연결 종료 중");
        int current = client.reconnect();
        try (var next = new Receiver(buyer)) {
            next.subscribeWithReceipt(message -> client.receive(current, message));
            long overlap = send("구독 확인 후 조회 전");
            assertThat(next.receive()).isEqualTo(overlap);
            var snapshot = fullHistory();
            assertThat(snapshot).extracting(ChatMessageResponse::messageId).contains(overlap);

            // 조회 결과가 도착했지만 아직 병합하지 않은 동안 PR 1과 같은 공백 메시지를 보낸다.
            long gap = send("조회 후 병합 전");
            assertThat(next.receive()).isEqualTo(gap);
            client.complete(current, snapshot);
            long live = send("병합 후");
            assertThat(next.receive()).isEqualTo(live);
            assertThat(storedIds()).hasSize(5);
            assertThat(client.ids()).containsExactlyElementsOf(storedIds());
        }
    }

    @Test
    void retryDiscardsStaleHistoryAndFramesFromPreviousConnection() throws Exception {
        var client = new ChatSyncClient();
        int previous = client.reconnect();
        List<ChatMessageResponse> stale;
        try (var first = new Receiver(buyer)) {
            first.subscribeWithReceipt(message -> client.receive(previous, message));
            stale = fullHistory();
        }
        long offline = send("재시도 전");
        int current = client.reconnect();
        try (var retry = new Receiver(buyer)) {
            retry.subscribeWithReceipt(message -> client.receive(current, message));
            var snapshot = fullHistory();
            long buffered = send("재시도 중");
            assertThat(retry.receive()).isEqualTo(buffered);
            // 오래된 프레임은 현재 이력에 없는 ID로 만들어 잘못된 병합을 감지한다.
            var staleFrame = json.valueToTree(snapshot.getFirst());
            ((tools.jackson.databind.node.ObjectNode) staleFrame).put("messageId", Long.MAX_VALUE);
            client.receive(previous, json.treeToValue(staleFrame, ChatMessageResponse.class));
            client.complete(previous, stale);
            assertThat(client.ids()).isEmpty();
            client.complete(current, snapshot);
            assertThat(client.ids()).containsExactly(offline, buffered);
        }
    }

    @RepeatedTest(10)
    void incrementalReconnectFreezesUpperBoundAndDoesNotAdvanceCursorFromLiveFrames() throws Exception {
        var client = new ChatSyncClient();
        long known = send("이미 동기화");
        int initial = client.reconnect();
        try (var first = new Receiver(buyer)) {
            first.subscribeWithReceipt(message -> client.receive(initial, message));
            client.complete(initial, fullHistory());
        }
        long offline = send("연결 종료 중");
        long image = images.saveImageMessage(buyer.getId(), room, "https://example.invalid/image.png").messageId();
        int current = client.reconnect();
        try (var next = new Receiver(buyer)) {
            next.subscribeWithReceipt(message -> client.receive(current, message));
            long overlap = send("구독 확인 후 조회 전");
            assertThat(next.receive()).isEqualTo(overlap);
            var firstPage = sync(client.cursor(), null, 2);
            assertThat(firstPage.messages()).extracting(ChatMessageResponse::messageId).containsExactly(offline, image);
            assertThat(firstPage.hasNext()).isTrue();
            assertThat(firstPage.throughMessageId()).isEqualTo(overlap);
            client.acceptPage(current, firstPage);
            assertThat(client.cursor()).isEqualTo(known);
            assertThat(client.ids()).containsExactly(known);

            long buffered = send("페이지 사이");
            assertThat(next.receive()).isEqualTo(buffered);
            var lastPage = sync(firstPage.nextAfterMessageId(), firstPage.throughMessageId(), 2);
            assertThat(lastPage.messages()).extracting(ChatMessageResponse::messageId).containsExactly(overlap);
            assertThat(lastPage.hasNext()).isFalse();
            client.acceptPage(current, lastPage);
            long live = send("병합 후");
            assertThat(next.receive()).isEqualTo(live);
            assertThat(client.ids()).containsExactlyElementsOf(storedIds());
            assertThat(client.cursor()).isEqualTo(overlap);
            var catchUp = sync(client.cursor(), null, 2);
            assertThat(catchUp.messages()).extracting(ChatMessageResponse::messageId).containsExactly(buffered, live);
            assertThat(catchUp.hasNext()).isFalse();
        }
    }

    @Test
    void interruptedPageRestartsFromLastCompletedCursorAndIgnoresLateResult() {
        var client = new ChatSyncClient();
        long one = send("첫 페이지");
        long two = send("두 번째 페이지");
        int old = client.reconnect();
        var first = sync(0, null, 1);
        client.acceptPage(old, first);
        var delayed = sync(first.nextAfterMessageId(), first.throughMessageId(), 1);
        int retry = client.reconnect();
        client.acceptPage(old, delayed);
        assertThat(client.cursor()).isZero();
        assertThat(client.ids()).isEmpty();
        client.acceptPage(retry, sync(client.cursor(), null, 100));
        assertThat(client.ids()).containsExactly(one, two);
        assertThat(client.cursor()).isEqualTo(two);
        assertThat(sync(two, null, 1)).isEqualTo(new ChatMessageSyncResponse(List.of(), two, two, false));
    }

    @Test
    void syncChecksMembershipAndRejectsMissingOrForeignCursors() {
        assertThat(sync(0, null, 100)).isEqualTo(new ChatMessageSyncResponse(List.of(), 0, 0, false));
        var other = rooms.saveAndFlush(ChatRoom.create(posts.saveAndFlush(Post.builder().user(seller)
            .title("다른 상품").description("테스트").price(100L).productCategory(ProductCategory.GOODS)
            .productCondition(ProductCondition.NEW).productStatus(ProductStatus.ON_SALE).build()), buyer, seller));
        long one = send("첫 메시지");
        long foreign = chat.sendTextMessage(seller.getId(), other.getId(), "다른 방").messageId();
        long two = send("두 번째");
        assertThat(sync(one, null, 1).messages()).extracting(ChatMessageResponse::messageId).containsExactly(two);
        for (var query : List.of("afterMessageId=" + foreign, "throughMessageId=" + foreign,
                "afterMessageId=-1", "afterMessageId=" + Long.MAX_VALUE, "throughMessageId=0",
                "afterMessageId=" + two + "&throughMessageId=" + one)) {
            assertSyncError(buyer, query, 400, "CHAT_009");
        }
        assertSyncError(user(), "afterMessageId=" + foreign, 403, "CHAT_003");
        assertSyncError(buyer, "size=0", 400, "COMMON_001");
        assertSyncError(buyer, "size=101", 400, "COMMON_001");
        assertThat(fullHistory()).extracting(ChatMessageResponse::messageId).containsExactly(one, two);
    }

    @Test
    void defaultPageSizeCapsTheResponseAndTheLastPageContainsOnlyTheRemainder() {
        jdbc.update("""
            insert into chat_messages (chat_room_id, sender_id, message_type, content, is_read, created_at)
            select ?, ?, 'TEXT', '페이지 경계', false, current_timestamp from generate_series(1, 101)
            """, room, seller.getId());
        var ids = storedIds();
        var data = syncRequest(buyer, "").retrieve().body(JsonNode.class).required("data");
        var first = json.treeToValue(data, ChatMessageSyncResponse.class);
        assertThat(first.messages()).extracting(ChatMessageResponse::messageId)
            .containsExactlyElementsOf(ids.subList(0, 100));
        assertThat(first.nextAfterMessageId()).isEqualTo(ids.get(99));
        assertThat(first.hasNext()).isTrue();
        var last = sync(first.nextAfterMessageId(), first.throughMessageId(), 100);
        assertThat(last.messages()).extracting(ChatMessageResponse::messageId).containsExactly(ids.getLast());
        assertThat(last.hasNext()).isFalse();
    }

    @Test
    void invalidCursorFallsBackToFullHistoryWhileStillBuffering() throws Exception {
        var client = new ChatSyncClient();
        int current = client.reconnect();
        long old = send("복구 대상");
        try (var receiver = new Receiver(buyer)) {
            receiver.subscribeWithReceipt(message -> client.receive(current, message));
            assertSyncError(buyer, "afterMessageId=" + Long.MAX_VALUE, 400, "CHAT_009");
            var history = fullHistory();
            long buffered = send("복구 중");
            assertThat(receiver.receive()).isEqualTo(buffered);
            client.complete(current, history);
            assertThat(client.ids()).containsExactly(old, buffered);
            assertThat(client.cursor()).isEqualTo(old);
        }
    }

    @Test
    void manualIndexCanBeInstalledTwiceOnAnExistingTable() throws Exception {
        try (var file = getClass().getResourceAsStream("/db/manual/chat_message_sync_index.sql")) {
            String sql = new String(file.readAllBytes(), StandardCharsets.UTF_8);
            jdbc.execute("drop index idx_chat_messages_room_id_id");
            jdbc.execute(sql);
            jdbc.execute(sql);
            assertThat(jdbc.queryForObject("""
                select pg_get_indexdef(indexrelid) from pg_index
                where indexrelid = 'idx_chat_messages_room_id_id'::regclass
                and indrelid = 'chat_messages'::regclass and indisvalid
                """, String.class)).endsWith("(chat_room_id, id)");
        }
    }

    ChatMessageSyncResponse sync(long after, Long through, int size) {
        String query = "afterMessageId=" + after + "&size=" + size
            + (through == null ? "" : "&throughMessageId=" + through);
        var data = syncRequest(buyer, query).retrieve().body(JsonNode.class).required("data");
        return json.treeToValue(data, ChatMessageSyncResponse.class);
    }

    private void assertSyncError(User actor, String query, int status, String code) {
        syncRequest(actor, query).exchange((request, response) -> {
            assertThat(response.getStatusCode().value()).isEqualTo(status);
            assertThat(response.bodyTo(JsonNode.class).required("error").required("code").asString()).isEqualTo(code);
            return null;
        });
    }

    private RestClient.RequestHeadersSpec<?> syncRequest(User actor, String query) {
        return http.get().uri("/api/chat-rooms/{id}/messages/sync?" + query, room)
            .headers(h -> h.setBearerAuth(jwt.createAccessToken(actor.getId())));
    }

    long send(String text) {
        return http.post().uri("/api/chat-rooms/{id}/messages/text", room)
            .headers(h -> h.setBearerAuth(jwt.createAccessToken(seller.getId())))
            .body(Map.of("content", text)).retrieve().body(JsonNode.class)
            .required("data").required("messageId").asLong();
    }

    private List<Long> history() {
        return fullHistory().stream().map(ChatMessageResponse::messageId).toList();
    }

    List<ChatMessageResponse> fullHistory() {
        return http.get().uri("/api/chat-rooms/{id}/messages", room)
            .headers(h -> h.setBearerAuth(jwt.createAccessToken(buyer.getId())))
            .retrieve().body(JsonNode.class).required("data").values().stream()
            .map(row -> json.treeToValue(row, ChatMessageResponse.class)).toList();
    }

    List<Long> storedIds() {
        return jdbc.queryForList("select id from chat_messages where chat_room_id = ? order by id", Long.class, room);
    }

    final class Receiver implements AutoCloseable {
        private final WebSocketStompClient client = new WebSocketStompClient(new StandardWebSocketClient());
        private final StompSession session;
        private final BlockingQueue<Long> received = new LinkedBlockingQueue<>();
        private final CountDownLatch ready = new CountDownLatch(1);

        Receiver(User user) throws Exception {
            client.setTaskScheduler(messageBrokerTaskScheduler);
            client.setMessageConverter(new SimpleMessageConverter());
            var connect = new StompHeaders();
            connect.set(HttpHeaders.AUTHORIZATION, "Bearer " + jwt.createAccessToken(user.getId()));
            session = client.connectAsync("ws://127.0.0.1:" + port + "/ws/websocket",
                new WebSocketHttpHeaders(), connect, new StompSessionHandlerAdapter() {}).get(10, TimeUnit.SECONDS);
        }

        void subscribeWithReceipt(Consumer<ChatMessageResponse> onMessage) throws Exception {
            var headers = new StompHeaders();
            headers.setDestination("/sub/chat-rooms/" + room);
            headers.setReceipt(UUID.randomUUID().toString());
            var confirmed = new CompletableFuture<String>();
            session.subscribe(headers, new StompFrameHandler() {
                public Type getPayloadType(StompHeaders headers) { return byte[].class; }
                public void handleFrame(StompHeaders headers, Object payload) {
                    var message = json.readValue((byte[]) payload, ChatMessageResponse.class);
                    onMessage.accept(message);
                    received.add(message.messageId());
                }
            }).addReceiptTask(response -> confirmed.complete(response.getReceiptId()));
            assertThat(confirmed.get(5, TimeUnit.SECONDS)).isEqualTo(headers.getReceipt());
        }

        void subscribeAndWait() {
            String destination = "/sub/chat-rooms/" + room;
            session.subscribe(destination, new StompFrameHandler() {
                public Type getPayloadType(StompHeaders headers) { return byte[].class; }
                public void handleFrame(StompHeaders headers, Object payload) {
                    var frame = json.readTree((byte[]) payload);
                    if (frame.has("probe")) ready.countDown();
                    else received.add(frame.required("messageId").asLong());
                }
            });
            // 테스트 방에서만 탐침을 보내 실제 구독 등록을 확인한다. 메시지 큐는 비우지 않는다.
            await().atMost(Duration.ofSeconds(5)).until(() -> {
                broker.convertAndSend(destination, json.createObjectNode().put("probe", true));
                return ready.await(100, TimeUnit.MILLISECONDS);
            });
        }

        Long receive() throws InterruptedException {
            return received.poll(5, TimeUnit.SECONDS);
        }

        @Override public void close() {
            if (session.isConnected()) session.disconnect();
            client.stop();
        }
    }

    @Test
    void identityAloneAllowsLaterIdToCommitFirst() {
        // 대조군에서만 서비스의 사용자 락을 우회하고 두 독립 트랜잭션의 커밋 순서를 뒤집는다.
        var independent = new TransactionTemplate(transactions);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        ChatRoom target = rooms.findById(room).orElseThrow();
        long cursor = independent.execute(outer -> {
            long earlier = messages.saveAndFlush(ChatMessage.createTextMessage(target, buyer, "먼저 발급")).getId();
            long later = independent.execute(inner ->
                messages.saveAndFlush(ChatMessage.createTextMessage(target, seller, "먼저 커밋")).getId());
            assertThat(later).isGreaterThan(earlier);
            List<Long> visible = independent.execute(reader -> storedIds());
            assertThat(visible).containsExactly(later);
            return later;
        });
        assertThat(storedIds()).hasSize(2).allMatch(id -> id <= cursor);
    }

    @ParameterizedTest
    @CsvSource({"TEXT,TEXT", "TEXT,IMAGE", "IMAGE,TEXT", "IMAGE,IMAGE"})
    void oppositeSenderWaitsOnUsersBeforeAllocatingId(MessageType firstType, MessageType secondType) throws Exception {
        var tx = new TransactionTemplate(transactions);
        var secondPid = new CompletableFuture<Integer>();
        var secondId = new FutureTask<Long>(() -> tx.execute(other -> {
            secondPid.complete(backendPid());
            return save(seller, secondType).messageId();
        }));
        try (var executor = Executors.newSingleThreadExecutor()) {
            long firstId = tx.execute(status -> {
                int firstPid = backendPid();
                long id = save(buyer, firstType).messageId();
                executor.execute(secondId);
                // 같은 방의 UPDATE 대기와 사용자 잠금 대기를 구분한다.
                await().atMost(Duration.ofSeconds(5)).until(() -> jdbc.queryForObject("""
                    select exists (select 1 from pg_stat_activity
                        where pid = ? and ? = any(pg_blocking_pids(pid))
                        and query ilike '%from %users %for %update%')
                    """, Boolean.class, secondPid.get(3, TimeUnit.SECONDS), firstPid));
                assertThat(jdbc.queryForObject("""
                    select last_value from pg_sequences where schemaname = current_schema()
                    and sequencename = 'chat_messages_id_seq'
                    """, Long.class)).isEqualTo(id);
                return id;
            });
            long nextId = secondId.get(10, TimeUnit.SECONDS);
            assertThat(nextId).isGreaterThan(firstId);
            assertThat(storedIds()).containsExactly(firstId, nextId);
        }
    }

    private int backendPid() {
        return jdbc.queryForObject("select pg_backend_pid()", Integer.class);
    }

    private ChatMessageResponse save(User sender, MessageType type) {
        return type == MessageType.TEXT ? chat.sendTextMessage(sender.getId(), room, "동시 전송")
            : images.saveImageMessage(sender.getId(), room, "https://example.invalid/image.png");
    }
}
