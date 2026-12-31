// 채팅방 증분 조회 결과와 이번 동기화의 고정 상한 및 다음 조회 기준을 전달한다.
package com.kitschcatch.backend.domain.chat.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

public record ChatMessageSyncResponse(
    List<ChatMessageResponse> messages,
    @Schema(description = "다음 페이지의 afterMessageId로 사용할 마지막 반환 ID") long nextAfterMessageId,
    @Schema(description = "첫 페이지에서 정한 이번 동기화의 마지막 메시지 ID") long throughMessageId,
    boolean hasNext
) {}
