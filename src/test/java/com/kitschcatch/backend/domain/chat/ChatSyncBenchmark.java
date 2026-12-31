// 같은 채팅방에서 재접속 수신 공백과 전체·증분 조회의 시간, 전송량, DB 비용을 측정한다.
package com.kitschcatch.backend.domain.chat;

import static org.assertj.core.api.Assertions.assertThat;

import com.kitschcatch.backend.domain.chat.dto.ChatMessageResponse;
import com.kitschcatch.backend.domain.chat.dto.ChatMessageSyncResponse;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

final class ChatSyncBenchmark {
    private record History(List<ChatMessageResponse> data) {}
    private record Delta(ChatMessageSyncResponse data) {}
    private record Db(long calls, long rows, double milliseconds, long blocks) {}

    private final ChatReconnectPostgresTest test;
    private final Path output = Path.of("build", "chat-benchmark");
    private final String token;

    ChatSyncBenchmark(ChatReconnectPostgresTest test) {
        this.test = test;
        token = test.jwt.createAccessToken(test.buyer.getId());
    }

    void run() throws Exception {
        Files.createDirectories(output);
        // 앞 단계에서 중단된 실행이 이전 누락 실험 결과와 섞이지 않게 한다.
        Files.writeString(output.resolve("delivery.csv"), "");
        Files.writeString(output.resolve("db.csv"), "history,mode,samples,calls,rows,exec_ms,blocks\n");
        boolean smoke = "true".equals(System.getenv("CHAT_BENCHMARK_SMOKE"));
        try (var csv = new PrintWriter(Files.newBufferedWriter(output.resolve("latency.csv")))) {
            csv.println("history,round,mode,rows,bytes,http_us,sync_us");
            for (int size : new int[]{100, 1000, 10000, 100000}) {
                int rounds = switch (size) {
                    case 10000 -> 1000;
                    case 100000 -> 40;
                    default -> 100;
                };
                measureSize(csv, size, smoke ? 2 : rounds);
            }
            assertThat(csv.checkError()).isFalse();
        }
        reproduce(smoke ? 3 : 1000);
    }

    private void measureSize(PrintWriter csv, int size, int rounds) throws Exception {
        String path = "/api/chat-rooms/" + test.room + "/messages";
        test.jdbc.update("""
            insert into chat_messages (chat_room_id, sender_id, message_type, content, is_read, created_at)
            select ?, ?, 'TEXT', '재접속 측정용 메시지', false, timestamp '2026-01-01' + i * interval '1 second'
            from generate_series(1, ?) i
            """, test.room, test.seller.getId(), size + 5);
        test.jdbc.execute("analyze chat_messages");
        var ids = test.storedIds();
        assertThat(ids).hasSize(size + 5);
        var cache = test.fullHistory().subList(0, size);
        long after = ids.get(size - 1);
        assertThat(cache.getLast().messageId()).isEqualTo(after);
        for (int round = -(size == 100000 ? 2 : 5); round < rounds; round++) {
            for (int turn = 0; turn < 2; turn++) {
                boolean delta = (round + turn) % 2 == 0;
                String url = delta ? path + "/sync?afterMessageId=" + after : path;
                var client = new ChatSyncClient();
                client.complete(client.reconnect(), cache);
                long start = System.nanoTime();
                int generation = client.reconnect();
                try (var receiver = test.new Receiver(test.buyer)) {
                    receiver.subscribeWithReceipt(message -> client.receive(generation, message));
                    long httpStart = System.nanoTime();
                    byte[] body = get(url);
                    long httpEnd = System.nanoTime();
                    int rows;
                    if (delta) {
                        var page = test.json.readValue(body, Delta.class).data();
                        client.acceptPage(generation, page);
                        rows = page.messages().size();
                    } else {
                        var history = test.json.readValue(body, History.class).data();
                        client.complete(generation, history);
                        rows = history.size();
                    }
                    var visible = client.ids();
                    long end = System.nanoTime();
                    assertThat(visible.equals(ids)).as("이력 %d건, 회차 %d, 증분 여부 %s", size, round, delta).isTrue();
                    assertThat(rows).isEqualTo(delta ? 5 : size + 5);
                    if (round >= 0) csv.printf("%d,%d,%s,%d,%d,%d,%d%n", size, round,
                        delta ? "delta" : "full", rows, body.length, (httpEnd - httpStart) / 1000, (end - start) / 1000);
                }
            }
            csv.flush();
        }
        measureDb(size, "full", path);
        measureDb(size, "delta", path + "/sync?afterMessageId=" + after);
        test.createRoom();
    }

    private byte[] get(String url) {
        return test.http.get().uri(url).headers(h -> h.setBearerAuth(token)).retrieve().body(byte[].class);
    }

    private Db stats() {
        return test.jdbc.queryForObject("""
            select sum(calls), sum(rows), sum(total_exec_time), sum(shared_blks_hit + shared_blks_read)
            from public.pg_stat_statements
            where dbid = (select oid from pg_database where datname = current_database())
              and query ilike 'select %'
              and strpos(lower(query), ' from ' || current_schema() || '.chat_messages ') > 0
            """, (rs, n) -> new Db(rs.getLong(1), rs.getLong(2), rs.getDouble(3), rs.getLong(4)));
    }

    private void measureDb(int size, String mode, String url) throws Exception {
        var before = stats();
        int samples = 10;
        for (int i = 0; i < samples; i++) get(url);
        var after = stats();
        assertThat(after.calls() - before.calls()).isEqualTo(samples * (mode.equals("full") ? 1L : 3L));
        String line = String.format(Locale.ROOT, "%d,%s,%d,%d,%d,%.4f,%d%n", size, mode, samples,
            after.calls() - before.calls(), after.rows() - before.rows(),
            after.milliseconds() - before.milliseconds(), after.blocks() - before.blocks());
        // 앞 단계에서 중단된 실행이 이전 누락 실험 결과와 섞이지 않게 한다.
        Files.writeString(output.resolve("delivery.csv"), "");
        Files.writeString(output.resolve("db.csv"), line, java.nio.file.StandardOpenOption.APPEND);
    }

    private void reproduce(int rounds) throws Exception {
        var baseline = new ChatSyncClient();
        var full = new ChatSyncClient();
        var delta = new ChatSyncClient();
        try (var csv = new PrintWriter(Files.newBufferedWriter(output.resolve("delivery.csv")))) {
            csv.println("round,mode,stored,missing,duplicates");
            for (int round = 0; round <= rounds; round++) {
                int b = baseline.reconnect();
                int f = full.reconnect();
                int d = delta.reconnect();
                try (var late = test.new Receiver(test.buyer);
                     var first = test.new Receiver(test.buyer);
                     var second = test.new Receiver(test.buyer)) {
                    first.subscribeWithReceipt(m -> full.receive(f, m));
                    second.subscribeWithReceipt(m -> delta.receive(d, m));
                    long overlap = test.send("구독 후 조회 전");
                    assertThat(first.receive()).isEqualTo(overlap);
                    assertThat(second.receive()).isEqualTo(overlap);
                    var history = test.fullHistory();
                    var page = test.sync(delta.cursor(), null, 100);
                    long gap = test.send("조회 후 병합 전");
                    assertThat(first.receive()).isEqualTo(gap);
                    assertThat(second.receive()).isEqualTo(gap);
                    late.subscribeWithReceipt(m -> baseline.receive(b, m));
                    baseline.complete(b, history);
                    full.complete(f, history);
                    delta.acceptPage(d, page);
                    long live = test.send("병합 후");
                    assertThat(late.receive()).isEqualTo(live);
                    assertThat(first.receive()).isEqualTo(live);
                    assertThat(second.receive()).isEqualTo(live);
                    var stored = new HashSet<>(test.storedIds());
                    check(csv, round, "late", stored, baseline.ids(), List.of(gap));
                    check(csv, round, "full", stored, full.ids(), List.of());
                    check(csv, round, "delta", stored, delta.ids(), List.of());
                    csv.flush();
                }
            }
            assertThat(csv.checkError()).isFalse();
        }
    }

    private void check(PrintWriter csv, int round, String mode, HashSet<Long> stored,
            List<Long> visible, List<Long> expectedMissing) {
        var unique = new HashSet<>(visible);
        var missing = new HashSet<>(stored);
        missing.removeAll(unique);
        int duplicates = visible.size() - unique.size();
        if (round > 0) csv.printf("%d,%s,%d,%d,%d%n", round, mode, stored.size(), missing.size(), duplicates);
        assertThat(missing).containsExactlyInAnyOrderElementsOf(expectedMissing);
        assertThat(stored.containsAll(unique)).isTrue();
        assertThat(duplicates).isZero();
    }
}
