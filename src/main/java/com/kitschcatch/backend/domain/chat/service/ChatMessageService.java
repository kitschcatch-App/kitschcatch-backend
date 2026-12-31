package com.kitschcatch.backend.domain.chat.service;

import com.kitschcatch.backend.domain.notification.NotificationEvents;
import com.kitschcatch.backend.domain.chat.dto.ChatImageUploadUrl;
import com.kitschcatch.backend.domain.chat.dto.ChatMessageResponse;
import com.kitschcatch.backend.domain.chat.dto.ChatMessageSyncResponse;
import com.kitschcatch.backend.domain.chat.dto.ChatReadResponse;
import com.kitschcatch.backend.domain.chat.entity.ChatMessage;
import com.kitschcatch.backend.domain.chat.entity.ChatRoom;
import com.kitschcatch.backend.domain.chat.repository.ChatMessageRepository;
import com.kitschcatch.backend.domain.chat.repository.ChatRoomRepository;
import com.kitschcatch.backend.domain.chat.storage.ChatImageStorage;
import com.kitschcatch.backend.domain.user.entity.User;
import com.kitschcatch.backend.domain.user.repository.UserRepository;
import com.kitschcatch.backend.global.exception.BusinessException;
import com.kitschcatch.backend.global.exception.ErrorCode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

// HTTP와 STOMP 양쪽에서 재사용할 채팅 메시지 저장 및 조회 로직을 담당한다.
@Service
@RequiredArgsConstructor
public class ChatMessageService {

    @org.springframework.beans.factory.annotation.Autowired
    private ApplicationEventPublisher notificationPublisher;

	private static final int MAX_TEXT_LENGTH = 1000;
	private static final String IMAGE_MESSAGE_PREVIEW_TEXT = "[이미지]";
	private static final String TEMP_CHAT_IMAGE_BASE_URL = "https://temp.kitschcatch.local/chat-images";

	private final ChatMessageRepository chatMessageRepository;
	private final ChatRoomRepository chatRoomRepository;
	private final UserRepository userRepository;
	private final ChatImageStorage chatImageStorage;
	private final ChatMessageCommandService chatMessageCommandService;
	private final ChatContactPolicy contactPolicy;


	@Transactional(readOnly = true)
	public List<ChatMessageResponse> getMessages(Long userId, Long chatRoomId) {
		// 채팅방 조회
		ChatRoom chatRoom = getChatRoom(chatRoomId);
		// 채팅방 참여자인지 확인
		validateChatRoomParticipant(chatRoom, userId);
		// 해당 채팅방의 메세지를 오름차순으로 조회
		return chatMessageRepository.findByChatRoomIdOrderByCreatedAtAscIdAsc(chatRoomId).stream()
			.map(ChatMessageResponse::from)
			.toList();
	}

    @Transactional(readOnly = true)
    public ChatMessageSyncResponse syncMessages(Long userId, Long roomId, long after, Long through, int size) {
        validateChatRoomParticipant(getChatRoom(roomId), userId);
        if (size < 1 || size > 100) throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
        if (after < 0 || (through != null && (through <= 0 || through < after))
                || (after > 0 && !chatMessageRepository.existsByChatRoomIdAndId(roomId, after))
                || (through != null && !chatMessageRepository.existsByChatRoomIdAndId(roomId, through))) {
            throw new BusinessException(ErrorCode.CHAT_SYNC_CURSOR_INVALID);
        }

        // 첫 페이지에서만 상한을 정한다. 이후 발행된 메시지는 실시간 버퍼와 다음 동기화가 맡는다.
        long upper = through == null ? chatMessageRepository.latestMessageId(roomId) : through;
        if (after == upper) return new ChatMessageSyncResponse(List.of(), after, upper, false);

        var page = chatMessageRepository.findSyncPage(roomId, after, upper, Limit.of(size)).stream()
            .map(ChatMessageResponse::from).toList();
        if (page.isEmpty()) throw new BusinessException(ErrorCode.CHAT_SYNC_CURSOR_INVALID);
        long next = page.getLast().messageId();
        return new ChatMessageSyncResponse(page, next, upper, next < upper);
    }

	// 텍스트 메세지 저장
	@Transactional
	public ChatMessageResponse sendTextMessage(Long userId, Long chatRoomId, String content) {

		// 메세지 내용이 비어있는지 검사
		validateTextContent(content);
		// 채팅방 검증
		ChatRoom chatRoom = getChatRoom(chatRoomId);
		// 채팅방 참여자인지 검증
		validateChatRoomParticipant(chatRoom, userId);

		contactPolicy.requireWritable(userId, ChatContactPolicy.opponentId(chatRoom, userId));

		// 텍스트 엔티티 생성
		User sender = getUser(userId);
		ChatMessage chatMessage = chatMessageRepository.saveAndFlush(
			ChatMessage.createTextMessage(chatRoom, sender, content)
		);

		chatRoom.updateLastMessage(content, chatMessage.getCreatedAt());
		if (notificationPublisher != null) {
		    notificationPublisher.publishEvent(
		        new NotificationEvents.ChatCreated(chatMessage));
		}
		return ChatMessageResponse.from(chatMessage);
	}

	@Transactional(readOnly = true)
	public ChatImageUploadUrl createChatImageUploadUrl(
			Long userId,
			Long chatRoomId,
			String originalFileName,
			String contentType
	) {
		ChatRoom chatRoom = getChatRoom(chatRoomId);
		validateChatRoomParticipant(chatRoom, userId);

		contactPolicy.requireAllowed(userId, ChatContactPolicy.opponentId(chatRoom, userId));

		return chatImageStorage.createUploadUrl(
				userId,
				chatRoomId,
				originalFileName,
				contentType
		);
	}

	public ChatMessageResponse sendImageMessage(Long userId, Long chatRoomId, String objectKey) {

		ChatRoom chatRoom = getChatRoom(chatRoomId);
		validateChatRoomParticipant(chatRoom, userId);

		contactPolicy.requireAllowed(userId, ChatContactPolicy.opponentId(chatRoom, userId));

		if (!chatImageStorage.isOwnedChatImageKey(userId, chatRoomId, objectKey)) {
			throw new BusinessException(ErrorCode.CHAT_IMAGE_FORBIDDEN);
		}

		if (!chatImageStorage.exists(objectKey)) {
			throw new BusinessException(ErrorCode.CHAT_IMAGE_NOT_FOUND);
		}

		String imageUrl = chatImageStorage.imageUrl(objectKey);

		return chatMessageCommandService.saveImageMessage(
				userId,
				chatRoomId,
				imageUrl
		);
	}

	@Transactional
	public ChatReadResponse markMessagesAsRead(Long userId, Long chatRoomId) {

		ChatRoom chatRoom = getChatRoom(chatRoomId);
		validateChatRoomParticipant(chatRoom, userId);

		// 상대방이 보낸 안읽은 메세지들 조회
		List<Long> unreadMessageIds = chatMessageRepository.findUnreadMessageIds(chatRoomId, userId);


		// 읽음 처리
		if (!unreadMessageIds.isEmpty()) {
			chatMessageRepository.markAsReadByIds(unreadMessageIds);
		}

		return new ChatReadResponse(
				chatRoomId,
				userId,
				unreadMessageIds,
				unreadMessageIds.size(),
				LocalDateTime.now()
		);
	}


	private ChatRoom getChatRoom(Long chatRoomId) {
		return chatRoomRepository.findChatRoomById(chatRoomId)
			.orElseThrow(() -> new BusinessException(ErrorCode.CHAT_ROOM_NOT_FOUND));
	}

	private User getUser(Long userId) {
		return userRepository.findById(userId)
			.orElseThrow(() -> new BusinessException(ErrorCode.INVALID_AUTH_TOKEN));
	}

	private void validateChatRoomParticipant(ChatRoom chatRoom, Long userId) {

		boolean isBuyer = chatRoom.getBuyer().getId().equals(userId);
		boolean isSeller = chatRoom.getSeller().getId().equals(userId);

		if (!isBuyer && !isSeller) {
			throw new BusinessException(ErrorCode.CHAT_ROOM_ACCESS_DENIED);
		}
	}

	private void validateTextContent(String content) {
		// 공백만 있는 메시지는 저장하지 않고 예외처리
		if (!StringUtils.hasText(content)) {
			throw new BusinessException(ErrorCode.MESSAGE_CONTENT_EMPTY);
		}

		if (content.length() > MAX_TEXT_LENGTH) {
			throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE, "메시지 내용은 1000자 이하여야 합니다.");
		}
	}
}
