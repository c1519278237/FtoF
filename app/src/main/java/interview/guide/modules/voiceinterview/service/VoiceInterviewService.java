package interview.guide.modules.voiceinterview.service;

import interview.guide.common.constant.CommonConstants.InterviewDefaults;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import interview.guide.modules.voiceinterview.dto.CreateSessionRequest;
import interview.guide.modules.voiceinterview.dto.VoiceInterviewMessageDTO;
import interview.guide.modules.voiceinterview.dto.SessionMetaDTO;
import interview.guide.modules.voiceinterview.dto.SessionResponseDTO;
import interview.guide.modules.voiceinterview.model.VoiceInterviewMessageEntity;
import interview.guide.modules.voiceinterview.model.VoiceInterviewSessionEntity;
import interview.guide.modules.voiceinterview.model.VoiceInterviewSessionStatus;
import interview.guide.modules.voiceinterview.repository.VoiceInterviewEvaluationRepository;
import interview.guide.modules.voiceinterview.repository.VoiceInterviewMessageRepository;
import interview.guide.modules.voiceinterview.repository.VoiceInterviewSessionRepository;
import interview.guide.modules.interview.round.InterviewRoundService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Voice Interview Service
 * 语音面试服务
 * <p>
 * Provides business logic for voice interview session management including:
 * - Session lifecycle management (create, end, retrieve)
 * - Phase transitions and state tracking
 * - Message persistence and conversation history
 * - Redis caching for active sessions
 * </p>
 */
@Service
@Slf4j
public class VoiceInterviewService {

    private final VoiceInterviewSessionRepository sessionRepository;
    private final VoiceInterviewMessageRepository messageRepository;
    private final VoiceInterviewEvaluationRepository evaluationRepository;
    private final RedissonClient redissonClient;
    private final VoiceInterviewProperties properties;
    private final VoiceInterviewEvaluationDispatcher evaluationDispatcher;
    private final InterviewRoundService roundService;

    private static final String SESSION_CACHE_KEY_PREFIX = "voice:interview:session:";
    private static final int CACHE_TTL_HOURS = 1;
    private static final String DEFAULT_USER_ID = "default";

    @Autowired
    public VoiceInterviewService(VoiceInterviewSessionRepository sessionRepository,
                                 VoiceInterviewMessageRepository messageRepository,
                                 VoiceInterviewEvaluationRepository evaluationRepository,
                                 RedissonClient redissonClient,
                                 VoiceInterviewProperties properties,
                                 VoiceInterviewEvaluationDispatcher evaluationDispatcher,
                                 InterviewRoundService roundService) {
        this.sessionRepository = sessionRepository;
        this.messageRepository = messageRepository;
        this.evaluationRepository = evaluationRepository;
        this.redissonClient = redissonClient;
        this.properties = properties;
        this.evaluationDispatcher = evaluationDispatcher;
        this.roundService = roundService;
    }

    /** Compatibility constructor retained for older unit tests and integrations. */
    public VoiceInterviewService(VoiceInterviewSessionRepository sessionRepository,
                                 VoiceInterviewMessageRepository messageRepository,
                                 RedissonClient redissonClient,
                                 VoiceInterviewProperties properties) {
        this(sessionRepository, messageRepository, null, redissonClient, properties, null, null);
    }

    /**
     * Create a new voice interview session
     * 创建新的语音面试会话
     *
     * @param request Session creation request with role type and phase configuration
     * @return SessionResponseDTO with session details and WebSocket URL
     */
    @Transactional
    public SessionResponseDTO createSession(CreateSessionRequest request) {
        boolean introEnabled = phaseEnabled(request.getIntroEnabled(), false);
        boolean techEnabled = phaseEnabled(request.getTechEnabled(), true);
        boolean projectEnabled = phaseEnabled(request.getProjectEnabled(), true);
        boolean hrEnabled = phaseEnabled(request.getHrEnabled(), true);
        if (!introEnabled && !techEnabled && !projectEnabled && !hrEnabled) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "至少需要启用一个语音面试阶段");
        }

        String effectiveSkillId = request.getSkillId() != null ? request.getSkillId() : InterviewDefaults.SKILL_ID;
        String effectiveLlmProvider = (request.getLlmProvider() != null && !request.getLlmProvider().isBlank())
            ? request.getLlmProvider()
            : properties.getLlmProvider();
        String effectiveInterviewMode = normalizeInterviewMode(request.getInterviewMode());

        VoiceInterviewSessionEntity session = VoiceInterviewSessionEntity.builder()
                .userId(DEFAULT_USER_ID)
                .planId(UUID.randomUUID().toString())
                .roleType(effectiveSkillId)
                .skillId(effectiveSkillId)
                .difficulty(request.getDifficulty() != null ? request.getDifficulty() : InterviewDefaults.DIFFICULTY)
                .customJdText(request.getCustomJdText())
                .resumeId(request.getResumeId())
                .introEnabled(introEnabled)
                .techEnabled(techEnabled)
                .projectEnabled(projectEnabled)
                .hrEnabled(hrEnabled)
                .llmProvider(effectiveLlmProvider)
                .interviewMode(effectiveInterviewMode)
                .liveEvaluationEnabled(Boolean.TRUE.equals(request.getLiveEvaluationEnabled()))
                .plannedDuration(request.getPlannedDuration())
                .currentPhase(determineFirstPhase(request))
                .build();

        VoiceInterviewSessionEntity saved = sessionRepository.save(session);
        if (roundService != null && saved.getPlanId() != null) {
            roundService.initializePlan(saved.getPlanId(), null, saved.getId(), enabledRoundCodes(request));
        }
        cacheSession(saved);

        log.info("Created voice interview session: {} with template: {}, phase: {}",
                saved.getId(), effectiveSkillId, saved.getCurrentPhase());

        return buildSessionResponse(saved);
    }

    /**
     * 仅当会话处于 IN_PROGRESS 状态时结束，用于 WebSocket 异常断开的兜底。
     * 正常结束的 endSession 已设为 COMPLETED，此方法不会重复操作。
     */
    @Transactional
    public void endSessionIfInProgress(String sessionId) {
        Long sessionIdLong = parseSessionId(sessionId);
        VoiceInterviewSessionEntity session = sessionRepository.findById(sessionIdLong).orElse(null);
        if (session == null || session.getStatus() != VoiceInterviewSessionStatus.IN_PROGRESS) {
            return;
        }
        log.info("Auto-ending IN_PROGRESS session {} after WebSocket disconnect", sessionId);
        endSession(session);
        triggerEvaluation(sessionIdLong);
    }

    /**
     * End interview session and update status
     * 结束面试会话并更新状态
     *
     * @param sessionId Session ID (String format, will be converted to Long)
     */
    @Transactional
    public void endSession(String sessionId) {
        Long sessionIdLong = parseSessionId(sessionId);
        if (sessionIdLong == null) {
            return;
        }
        VoiceInterviewSessionEntity session = sessionRepository.findById(sessionIdLong).orElse(null);

        if (session == null) {
            log.warn("Session not found: {}", sessionId);
            return;
        }

        if (session.getStatus() == VoiceInterviewSessionStatus.COMPLETED) {
            return;
        }
        endSession(session);
        triggerEvaluation(sessionIdLong);
    }

    private void endSession(VoiceInterviewSessionEntity session) {
        session.setEndTime(LocalDateTime.now());
        session.setCurrentPhase(VoiceInterviewSessionEntity.InterviewPhase.COMPLETED);
        session.setStatus(VoiceInterviewSessionStatus.COMPLETED);
        session.setActualDuration((int) Duration.between(session.getStartTime(), LocalDateTime.now()).toSeconds());
        session.setEvaluateStatus(AsyncTaskStatus.PENDING);

        sessionRepository.save(session);
        invalidateSessionCache(session.getId());

        log.info("Ended voice interview session: {}, duration: {} seconds, evaluation triggered",
                session.getId(), session.getActualDuration());
    }

    /**
     * Get session by ID with Redis cache fallback
     * 通过ID获取会话，支持Redis缓存
     *
     * @param sessionId Session ID (String format, will be converted to Long)
     * @return VoiceInterviewSessionEntity or null if not found
     */
    public VoiceInterviewSessionEntity getSession(String sessionId) {
        return getSession(parseSessionId(sessionId));
    }

    /**
     * Get session by ID with Redis cache fallback
     * 通过ID获取会话，支持Redis缓存
     *
     * @param sessionId Session ID as Long
     * @return VoiceInterviewSessionEntity or null if not found
     */
    public VoiceInterviewSessionEntity getSession(Long sessionId) {
        if (sessionId == null) {
            return null;
        }

        // Try cache first
        String cacheKey = getSessionCacheKey(sessionId);
        RBucket<VoiceInterviewSessionEntity> bucket = redissonClient.getBucket(cacheKey);
        VoiceInterviewSessionEntity cached = bucket.get();

        if (cached != null) {
            log.debug("Session {} found in cache", sessionId);
            return cached;
        }

        // Fallback to database
        return sessionRepository.findById(sessionId).orElse(null);
    }

    /**
     * Start a new interview phase
     * 开始新的面试阶段
     *
     * @param sessionId Session ID (String format)
     * @param phaseStr  Phase as string (INTRO, TECH, PROJECT, HR)
     */
    @Transactional
    public void startPhase(String sessionId, String phaseStr) {
        Long sessionIdLong = parseSessionId(sessionId);
        VoiceInterviewSessionEntity session = getSession(sessionIdLong);

        if (session == null) {
            log.warn("Cannot start phase - session not found: {}", sessionId);
            return;
        }

        try {
            VoiceInterviewSessionEntity.InterviewPhase newPhase =
                    VoiceInterviewSessionEntity.InterviewPhase.valueOf(phaseStr.toUpperCase());

            VoiceInterviewSessionEntity.InterviewPhase oldPhase = session.getCurrentPhase();
            session.setCurrentPhase(newPhase);
            sessionRepository.save(session);
            cacheSession(session); // Update cache

            if (roundService != null && session.getPlanId() != null
                && newPhase != VoiceInterviewSessionEntity.InterviewPhase.COMPLETED) {
                roundService.activateForSequentialFlow(session.getPlanId(), roundService.roundCodeForPhase(newPhase.name()));
                roundService.markStarted(session.getPlanId(), roundService.roundCodeForPhase(newPhase.name()));
            }

            log.info("Session {} transitioned from phase {} to {}", sessionId, oldPhase, newPhase);

        } catch (IllegalArgumentException e) {
            log.error("Invalid phase string: {}", phaseStr, e);
        }
    }

    /**
     * Get current phase for session
     * 获取会话当前阶段
     *
     * @param sessionId Session ID (String format)
     * @return Current InterviewPhase or null if session not found
     */
    public VoiceInterviewSessionEntity.InterviewPhase getCurrentPhase(String sessionId) {
        VoiceInterviewSessionEntity session = getSession(sessionId);
        return session != null ? session.getCurrentPhase() : null;
    }

    /**
     * Save dialogue message (user and AI text) to database
     * 保存对话消息（用户和AI文本）到数据库
     *
     * @param sessionId Session ID (String format)
     * @param userText  User's recognized speech text
     * @param aiText    AI's generated response text
     */
    @Transactional
    public void saveMessage(String sessionId, String userText, String aiText) {
        Long sessionIdLong = parseSessionId(sessionId);
        VoiceInterviewSessionEntity session = getSession(sessionIdLong);

        if (session == null) {
            log.warn("Cannot save message - session not found: {}", sessionId);
            return;
        }

        VoiceInterviewMessageEntity message = VoiceInterviewMessageEntity.builder()
                .sessionId(sessionIdLong)
                .messageType("DIALOGUE")
                .phase(session.getCurrentPhase())
                .roundCode(currentRoundCode(session))
                .userRecognizedText(userText)
                .aiGeneratedText(aiText)
                .sequenceNum(getNextSequenceNum(sessionIdLong))
                .build();

        messageRepository.save(message);
        log.debug("Saved message for session: {}, phase: {}, sequence: {}",
                sessionId, session.getCurrentPhase(), message.getSequenceNum());
    }

    /**
     * Save interviewer text as a standalone turn prompt.
     */
    @Transactional
    public VoiceInterviewMessageEntity saveAiMessage(String sessionId, String aiText) {
        Long sessionIdLong = parseSessionId(sessionId);
        VoiceInterviewSessionEntity session = getSession(sessionIdLong);

        if (session == null) {
            log.warn("Cannot save AI message - session not found: {}", sessionId);
            return null;
        }

        String normalizedAiText = normalizeText(aiText);
        if (normalizedAiText == null) {
            return null;
        }

        VoiceInterviewMessageEntity message = buildMessage(
            sessionIdLong,
            session.getCurrentPhase(),
            null,
            normalizedAiText
        );

        VoiceInterviewMessageEntity saved = messageRepository.save(message);
        log.debug("Saved AI prompt for session: {}, phase: {}, sequence: {}",
            sessionId, session.getCurrentPhase(), saved.getSequenceNum());
        return saved;
    }

    /**
     * Attach the latest submitted candidate answer to the most recent unanswered AI prompt.
     * Falls back to creating a user-only record if no pending AI prompt exists.
     */
    @Transactional
    public VoiceInterviewMessageEntity attachUserAnswer(String sessionId, String userText) {
        Long sessionIdLong = parseSessionId(sessionId);
        VoiceInterviewSessionEntity session = getSession(sessionIdLong);

        if (session == null) {
            log.warn("Cannot attach user answer - session not found: {}", sessionId);
            return null;
        }

        String normalizedUserText = normalizeText(userText);
        if (normalizedUserText == null) {
            return null;
        }

        Optional<VoiceInterviewMessageEntity> latestMessage =
            messageRepository.findTopBySessionIdOrderBySequenceNumDesc(sessionIdLong);
        if (latestMessage.isPresent()) {
            VoiceInterviewMessageEntity latest = latestMessage.get();
            if (isPendingAiPrompt(latest)) {
                latest.setUserRecognizedText(normalizedUserText);
                VoiceInterviewMessageEntity saved = messageRepository.save(latest);
                log.debug("Attached user answer to prompt for session: {}, sequence: {}",
                    sessionId, saved.getSequenceNum());
                return saved;
            }
        }

        VoiceInterviewMessageEntity message = buildMessage(
            sessionIdLong,
            session.getCurrentPhase(),
            normalizedUserText,
            null
        );
        VoiceInterviewMessageEntity saved = messageRepository.save(message);
        log.debug("Saved fallback user-only message for session: {}, phase: {}, sequence: {}",
            sessionId, session.getCurrentPhase(), saved.getSequenceNum());
        return saved;
    }

    /**
     * Get conversation history for a session
     * 获取会话的对话历史记录
     *
     * @param sessionId Session ID (String format)
     * @return List of messages ordered by sequence number
     */
    public List<VoiceInterviewMessageEntity> getConversationHistory(String sessionId) {
        Long sessionIdLong = parseSessionId(sessionId);
        return messageRepository.findBySessionIdOrderBySequenceNumAsc(sessionIdLong);
    }

    /**
     * Get conversation history as DTOs (for frontend)
     */
    public List<VoiceInterviewMessageDTO> getConversationHistoryDTO(String sessionId) {
        return getConversationHistory(sessionId).stream()
            .map(msg -> VoiceInterviewMessageDTO.builder()
                .id(msg.getId())
                .sessionId(msg.getSessionId())
                .messageType(msg.getMessageType())
                .phase(msg.getPhase() != null ? msg.getPhase().name() : null)
                .roundCode(msg.getRoundCode())
                .userRecognizedText(msg.getUserRecognizedText())
                .aiGeneratedText(msg.getAiGeneratedText())
                .timestamp(msg.getTimestamp())
                .sequenceNum(msg.getSequenceNum())
                .build())
            .collect(Collectors.toList());
    }

    /**
     * Pause interview session
     * 暂停面试会话
     *
     * @param sessionId Session ID
     * @param reason Pause reason (user_initiated or timeout)
     */
    @Transactional
    public void pauseSession(String sessionId, String reason) {
        Long sessionIdLong = parseSessionId(sessionId);

        VoiceInterviewSessionEntity session = sessionRepository.findById(sessionIdLong)
            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "会话不存在: " + sessionId));

        if (session.getStatus() == VoiceInterviewSessionStatus.PAUSED) {
            return;
        }
        if (session.getStatus() != VoiceInterviewSessionStatus.IN_PROGRESS) {
            throw new BusinessException(ErrorCode.BAD_REQUEST,
                "会话状态为 " + session.getStatus() + "，无法暂停"
            );
        }

        session.setStatus(VoiceInterviewSessionStatus.PAUSED);
        session.setPausedAt(LocalDateTime.now());

        sessionRepository.save(session);
        invalidateSessionCache(sessionIdLong);

        log.info("Session {} paused, reason: {}", sessionId, reason);
    }

    /**
     * Resume interview session
     * 恢复面试会话
     *
     * @param sessionId Session ID
     * @return SessionResponseDTO with WebSocket URL
     */
    @Transactional
    public SessionResponseDTO resumeSession(String sessionId) {
        Long sessionIdLong = parseSessionId(sessionId);

        VoiceInterviewSessionEntity session = sessionRepository.findById(sessionIdLong)
            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "会话不存在: " + sessionId));

        if (session.getStatus() != VoiceInterviewSessionStatus.PAUSED) {
            throw new BusinessException(ErrorCode.BAD_REQUEST,
                "会话状态为 " + session.getStatus() + "，无法恢复"
            );
        }

        session.setStatus(VoiceInterviewSessionStatus.IN_PROGRESS);
        session.setResumedAt(LocalDateTime.now());

        VoiceInterviewSessionEntity saved = sessionRepository.save(session);
        cacheSession(saved);

        log.info("Session {} resumed with {} messages in conversation history",
            sessionId, messageRepository.countBySessionId(sessionIdLong));

        return buildSessionResponse(saved);
    }

    /**
     * Get all sessions for a user
     * 获取用户所有会话
     *
     * @param userId User ID (optional, defaults to DEFAULT_USER_ID)
     * @param status Filter by status (optional)
     * @return List of session metadata
     */
    public List<SessionMetaDTO> getAllSessions(String userId, String status) {
        userId = userId != null ? userId : DEFAULT_USER_ID;

        List<VoiceInterviewSessionEntity> sessions;
        if (status != null && !status.isEmpty()) {
            VoiceInterviewSessionStatus statusEnum =
                VoiceInterviewSessionStatus.valueOf(status.toUpperCase());
            sessions = sessionRepository.findByUserIdAndStatusOrderByUpdatedAtDesc(userId, statusEnum);
        } else {
            sessions = sessionRepository.findByUserIdOrderByUpdatedAtDesc(userId);
        }

        return sessions.stream()
            .map(session -> SessionMetaDTO.builder()
                .sessionId(session.getId())
                .roleType(session.getRoleType())
                .interviewMode(resolveInterviewMode(session))
                .status(session.getStatus().name())
                .currentPhase(session.getCurrentPhase().name())
                .planId(session.getPlanId())
                .currentRoundCode(currentRoundCode(session))
                .interviewerRole(currentInterviewerRole(session))
                .createdAt(session.getCreatedAt())
                .updatedAt(session.getUpdatedAt())
                .actualDuration(session.getActualDuration())
                .messageCount(messageRepository.countBySessionId(session.getId()))
                .evaluateStatus(session.getEvaluateStatus() != null ? session.getEvaluateStatus().name() : null)
                .evaluateError(session.getEvaluateError())
                .overallScore(evaluationRepository.findBySessionId(session.getId())
                    .map(evaluation -> evaluation.getOverallScore())
                    .orElse(null))
                .build())
            .collect(Collectors.toList());
    }

    /**
     * Get session DTO by ID
     * 通过ID获取会话DTO
     *
     * @param sessionId Session ID as Long
     * @return SessionResponseDTO with session details or null if not found
     */
    public SessionResponseDTO getSessionDTO(Long sessionId) {
        VoiceInterviewSessionEntity session = getSession(sessionId);

        if (session == null) {
            return null;
        }

        return buildSessionResponse(session);
    }

    /**
     * Check if session should transition to next phase based on duration and question count
     * 检查是否应该转换到下一个阶段（基于时长和问题数量）
     *
     * @param session        Current session
     * @param phaseStartTime Time when current phase started
     * @param questionCount  Number of questions asked in current phase
     * @return true if should transition, false otherwise
     */
    public boolean shouldTransitionToNextPhase(VoiceInterviewSessionEntity session,
                                                LocalDateTime phaseStartTime,
                                                int questionCount) {
        VoiceInterviewSessionEntity.InterviewPhase currentPhase = session.getCurrentPhase();
        if (currentPhase == null || currentPhase == VoiceInterviewSessionEntity.InterviewPhase.COMPLETED) {
            return false;
        }

        Duration phaseDuration = Duration.between(phaseStartTime, LocalDateTime.now());
        VoiceInterviewProperties.DurationConfig config = getPhaseConfig(currentPhase);

        // Rule 1: Max duration reached (forced transition)
        if (phaseDuration.toMinutes() >= config.getMaxDuration()) {
            log.info("Phase {} reached max duration {} minutes, forcing transition",
                    currentPhase, config.getMaxDuration());
            return true;
        }

        // Rule 2: Min questions reached and sufficient information gathered (AI judgment)
        // For MVP, we use a simple heuristic based on question count
        if (questionCount >= config.getMaxQuestions()) {
            log.info("Phase {} reached max questions {}, suggesting transition",
                    currentPhase, config.getMaxQuestions());
            return true;
        }

        // Rule 3: Suggested duration reached with min questions
        if (phaseDuration.toMinutes() >= config.getSuggestedDuration()
                && questionCount >= config.getMinQuestions()) {
            log.info("Phase {} reached suggested duration {} with {} questions, suggesting transition",
                    currentPhase, config.getSuggestedDuration(), questionCount);
            return true;
        }

        return false;
    }

    /**
     * Get the next enabled phase after current phase
     * 获取当前阶段之后的下一个启用的阶段
     *
     * @param session Current session
     * @return Next InterviewPhase or COMPLETED if no more phases
     */
    public VoiceInterviewSessionEntity.InterviewPhase getNextPhase(VoiceInterviewSessionEntity session) {
        VoiceInterviewSessionEntity.InterviewPhase current = session.getCurrentPhase();
        if (current == null) {
            return getFirstEnabledPhase(session);
        }

        return switch (current) {
            case INTRO -> Boolean.TRUE.equals(session.getTechEnabled()) ? VoiceInterviewSessionEntity.InterviewPhase.TECH :
                    Boolean.TRUE.equals(session.getProjectEnabled()) ? VoiceInterviewSessionEntity.InterviewPhase.PROJECT :
                            Boolean.TRUE.equals(session.getHrEnabled()) ? VoiceInterviewSessionEntity.InterviewPhase.HR :
                                    VoiceInterviewSessionEntity.InterviewPhase.COMPLETED;
            case TECH -> Boolean.TRUE.equals(session.getProjectEnabled()) ? VoiceInterviewSessionEntity.InterviewPhase.PROJECT :
                    Boolean.TRUE.equals(session.getHrEnabled()) ? VoiceInterviewSessionEntity.InterviewPhase.HR :
                            VoiceInterviewSessionEntity.InterviewPhase.COMPLETED;
            case PROJECT -> Boolean.TRUE.equals(session.getHrEnabled()) ? VoiceInterviewSessionEntity.InterviewPhase.HR :
                            VoiceInterviewSessionEntity.InterviewPhase.COMPLETED;
            case HR, COMPLETED -> VoiceInterviewSessionEntity.InterviewPhase.COMPLETED;
        };
    }

    // ==================== Private Helper Methods ====================

    /**
     * Determine the first phase based on enabled phases
     * 根据启用的阶段确定第一个阶段
     */
    private VoiceInterviewSessionEntity.InterviewPhase determineFirstPhase(CreateSessionRequest request) {
        if (phaseEnabled(request.getIntroEnabled(), false)) return VoiceInterviewSessionEntity.InterviewPhase.INTRO;
        if (phaseEnabled(request.getTechEnabled(), true)) return VoiceInterviewSessionEntity.InterviewPhase.TECH;
        if (phaseEnabled(request.getProjectEnabled(), true)) return VoiceInterviewSessionEntity.InterviewPhase.PROJECT;
        if (phaseEnabled(request.getHrEnabled(), true)) return VoiceInterviewSessionEntity.InterviewPhase.HR;
        return VoiceInterviewSessionEntity.InterviewPhase.COMPLETED;
    }

    /**
     * Get first enabled phase from session
     */
    private VoiceInterviewSessionEntity.InterviewPhase getFirstEnabledPhase(VoiceInterviewSessionEntity session) {
        if (Boolean.TRUE.equals(session.getIntroEnabled())) return VoiceInterviewSessionEntity.InterviewPhase.INTRO;
        if (Boolean.TRUE.equals(session.getTechEnabled())) return VoiceInterviewSessionEntity.InterviewPhase.TECH;
        if (Boolean.TRUE.equals(session.getProjectEnabled())) return VoiceInterviewSessionEntity.InterviewPhase.PROJECT;
        if (Boolean.TRUE.equals(session.getHrEnabled())) return VoiceInterviewSessionEntity.InterviewPhase.HR;
        return VoiceInterviewSessionEntity.InterviewPhase.COMPLETED;
    }

    private SessionResponseDTO buildSessionResponse(VoiceInterviewSessionEntity session) {
        return SessionResponseDTO.builder()
                .sessionId(session.getId())
                .roleType(session.getRoleType())
                .interviewMode(resolveInterviewMode(session))
                .currentPhase(session.getCurrentPhase().name())
                .planId(session.getPlanId())
                .currentRoundCode(currentRoundCode(session))
                .interviewerRole(currentInterviewerRole(session))
                .status(session.getStatus().name())
                .startTime(session.getStartTime())
                .plannedDuration(session.getPlannedDuration())
                .webSocketUrl(String.format("ws://localhost:8080/ws/voice-interview/%d", session.getId()))
                .build();
    }

    /**
     * Get phase configuration from properties
     */
    private VoiceInterviewProperties.DurationConfig getPhaseConfig(VoiceInterviewSessionEntity.InterviewPhase phase) {
        return switch (phase) {
            case INTRO -> properties.getPhase().getIntro();
            case TECH -> properties.getPhase().getTech();
            case PROJECT -> properties.getPhase().getProject();
            case HR -> properties.getPhase().getHr();
            default -> new VoiceInterviewProperties.DurationConfig(0, 0, 0, 0, 0);
        };
    }

    /**
     * Get next sequence number for messages in a session
     */
    private int getNextSequenceNum(Long sessionId) {
        return (int) messageRepository.countBySessionId(sessionId) + 1;
    }

    private VoiceInterviewMessageEntity buildMessage(
        Long sessionId,
        VoiceInterviewSessionEntity.InterviewPhase phase,
        String userText,
        String aiText
    ) {
        return VoiceInterviewMessageEntity.builder()
            .sessionId(sessionId)
            .messageType("DIALOGUE")
            .phase(phase)
            .roundCode(roundService != null
                ? roundService.roundCodeForPhase(phase != null ? phase.name() : null) : null)
            .userRecognizedText(userText)
            .aiGeneratedText(aiText)
            .sequenceNum(getNextSequenceNum(sessionId))
            .build();
    }

    private boolean isPendingAiPrompt(VoiceInterviewMessageEntity message) {
        return message != null
            && normalizeText(message.getAiGeneratedText()) != null
            && normalizeText(message.getUserRecognizedText()) == null;
    }

    private String normalizeText(String text) {
        if (text == null) {
            return null;
        }
        String normalized = text.trim();
        return normalized.isEmpty() ? null : normalized;
    }

    private String resolveInterviewMode(VoiceInterviewSessionEntity session) {
        if (session == null) {
            return "VOICE";
        }
        if (session.getInterviewMode() != null && !session.getInterviewMode().isBlank()) {
            return normalizeInterviewMode(session.getInterviewMode());
        }
        return Boolean.TRUE.equals(session.getLiveEvaluationEnabled()) ? "VIDEO" : "VOICE";
    }

    private String normalizeInterviewMode(String interviewMode) {
        if (interviewMode == null || interviewMode.isBlank()) {
            return "VOICE";
        }
        return "VIDEO".equalsIgnoreCase(interviewMode.trim()) ? "VIDEO" : "VOICE";
    }

    private List<String> enabledRoundCodes(CreateSessionRequest request) {
        List<String> codes = new ArrayList<>();
        if (phaseEnabled(request.getIntroEnabled(), false)) codes.add("screening");
        if (phaseEnabled(request.getTechEnabled(), true)) codes.add("technical");
        if (phaseEnabled(request.getProjectEnabled(), true)) codes.add("project");
        if (phaseEnabled(request.getHrEnabled(), true)) codes.add("final");
        return codes;
    }

    private boolean phaseEnabled(Boolean value, boolean defaultValue) {
        return value == null ? defaultValue : value;
    }

    private String currentRoundCode(VoiceInterviewSessionEntity session) {
        if (session == null || session.getCurrentPhase() == null
            || session.getCurrentPhase() == VoiceInterviewSessionEntity.InterviewPhase.COMPLETED
            || roundService == null) {
            return null;
        }
        return roundService.roundCodeForPhase(session.getCurrentPhase().name());
    }

    private String currentInterviewerRole(VoiceInterviewSessionEntity session) {
        String roundCode = currentRoundCode(session);
        if (roundCode == null) return null;
        return roundService.definition(roundCode).interviewerRole();
    }

    /**
     * Update evaluation status on session entity (shared by Producer/Consumer/Controller)
     */
    public void updateEvaluateStatus(Long sessionId, AsyncTaskStatus status, String error) {
        try {
            sessionRepository.findById(sessionId).ifPresent(session -> {
                session.setEvaluateStatus(status);
                session.setEvaluateError(error);
                VoiceInterviewSessionEntity saved = sessionRepository.save(session);
                invalidateSessionCache(sessionId);
                cacheSession(saved);
                log.debug("Evaluation status updated: sessionId={}, status={}", sessionId, status);
            });
        } catch (Exception e) {
            log.error("Failed to update evaluation status: sessionId={}, status={}, error={}",
                    sessionId, status, e.getMessage(), e);
        }
    }

    /**
     * Trigger async evaluation for a session (called by Controller)
     */
    @Transactional
    public void triggerEvaluation(Long sessionId) {
        evaluationDispatcher.requestEvaluation(sessionId);
    }

    /**
     * 删除语音面试会话及其关联的消息和评估记录
     */
    @Transactional
    public void deleteSession(Long sessionId) {
        if (!sessionRepository.existsById(sessionId)) {
            throw new BusinessException(ErrorCode.VOICE_SESSION_NOT_FOUND, "会话不存在: " + sessionId);
        }
        evaluationRepository.findBySessionId(sessionId).ifPresent(evaluationRepository::delete);
        messageRepository.deleteBySessionId(sessionId);
        sessionRepository.deleteById(sessionId);
        log.info("Deleted voice interview session: {}", sessionId);
    }

    /**
     * Cache session in Redis
     */
    private void cacheSession(VoiceInterviewSessionEntity session) {
        String cacheKey = getSessionCacheKey(session.getId());
        RBucket<VoiceInterviewSessionEntity> bucket = redissonClient.getBucket(cacheKey);
        bucket.set(session, Duration.ofHours(CACHE_TTL_HOURS));
        log.debug("Cached session: {}", session.getId());
    }

    /**
     * Invalidate session cache in Redis
     */
    private void invalidateSessionCache(Long sessionId) {
        String cacheKey = getSessionCacheKey(sessionId);
        RBucket<VoiceInterviewSessionEntity> bucket = redissonClient.getBucket(cacheKey);
        bucket.delete();
        log.debug("Invalidated cache for session: {}", sessionId);
    }

    /**
     * Generate Redis cache key for session
     */
    private String getSessionCacheKey(Long sessionId) {
        return SESSION_CACHE_KEY_PREFIX + sessionId;
    }

    /**
     * Parse session ID from String to Long with error handling
     */
    private Long parseSessionId(String sessionId) {
        if (sessionId == null) {
            return null;
        }
        try {
            return Long.parseLong(sessionId);
        } catch (NumberFormatException e) {
            log.error("Invalid session ID format: {}", sessionId, e);
            return null;
        }
    }
}
