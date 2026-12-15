package dev.a2ahub.agent;

import dev.a2ahub.events.AgentEventPublisher;
import dev.a2ahub.security.SsrfValidator;
import dev.a2ahub.task.TaskRepository;
import dev.a2ahub.task.TaskState;
import dev.a2ahub.vector.EmbeddingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

@Service
public class AgentRegistryService {

    private static final Logger log = LoggerFactory.getLogger(AgentRegistryService.class);
    private final AgentRepository agentRepository;
    private final AgentSkillRepository agentSkillRepository;
    private final TaskRepository taskRepository;
    private final SsrfValidator ssrfValidator;
    private final EmbeddingService embeddingService;
    private final AgentEventPublisher eventPublisher;
    private final RestClient restClient;
    private final org.springframework.context.ApplicationContext applicationContext;

    public AgentRegistryService(AgentRepository agentRepository,
                                AgentSkillRepository agentSkillRepository,
                                TaskRepository taskRepository,
                                SsrfValidator ssrfValidator,
                                EmbeddingService embeddingService,
                                AgentEventPublisher eventPublisher,
                                RestClient.Builder restClientBuilder,
                                org.springframework.context.ApplicationContext applicationContext) {
        this.agentRepository = agentRepository;
        this.agentSkillRepository = agentSkillRepository;
        this.taskRepository = taskRepository;
        this.ssrfValidator = ssrfValidator;
        this.embeddingService = embeddingService;
        this.eventPublisher = eventPublisher;
        this.restClient = restClientBuilder.build();
        this.applicationContext = applicationContext;
    }

    public Agent register(String requestedUrl) {
        String agentUrl = normalizeUrl(requestedUrl);
        if (agentRepository.existsByUrl(agentUrl)) {
            throw new IllegalArgumentException("Agent with URL " + agentUrl + " is already registered.");
        }

        // Validate SSRF defenses before issuing outbound HTTP requests
        ssrfValidator.validateSafeRemoteUrl(agentUrl);

        String fetchUrl = agentUrl.endsWith("/")
                ? agentUrl + ".well-known/agent-card.json"
                : agentUrl + "/.well-known/agent-card.json";

        log.info("Fetching agent card from: {}", fetchUrl);

        AgentCard card;
        try {
            card = restClient.get()
                    .uri(URI.create(fetchUrl))
                    .retrieve()
                    .body(AgentCard.class);
        } catch (Exception e) {
            log.error("Failed to fetch agent card from {}", fetchUrl, e);
            throw new IllegalStateException("Failed to fetch agent card from " + fetchUrl + ": " + e.getMessage());
        }

        validateRegistrationCard(card, fetchUrl);

        // Generate vector embedding for semantic discovery before DB transaction
        String embeddingVector = embeddingService.generateAgentEmbedding(card);

        // Atomically persist agent, skills, and embedding in a short DB transaction
        Agent savedAgent;
        try {
            savedAgent = applicationContext.getBean(AgentRegistryService.class)
                .persistRegisteredAgent(agentUrl, card, embeddingVector);
        } catch (DataIntegrityViolationException e) {
            // Another request registered the same URL after our existsByUrl check.
            if (agentRepository.existsByUrl(agentUrl)) {
                throw new IllegalStateException("Agent with URL " + agentUrl + " is already registered.");
            }
            throw e;
        }

        // Broadcast registration event via WebSocket after successful commit
        eventPublisher.publishAgentRegistered(savedAgent);

        return savedAgent;
    }

    /**
     * Lowercases scheme and host and drops trailing slashes from the path, so that
     * {@code http://x:8081}, {@code http://x:8081/} and {@code HTTP://X:8081} are one agent.
     * Values that are not absolute URLs are returned trimmed and left to the SSRF check.
     */
    static String normalizeUrl(String url) {
        if (url == null) {
            return null;
        }
        String trimmed = url.trim();
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            return trimmed;
        }
        if (uri.getScheme() == null || uri.getRawAuthority() == null) {
            return trimmed;
        }
        StringBuilder sb = new StringBuilder(uri.getScheme().toLowerCase(Locale.ROOT)).append("://");
        if (uri.getHost() != null) {
            if (uri.getRawUserInfo() != null) {
                sb.append(uri.getRawUserInfo()).append('@');
            }
            sb.append(uri.getHost().toLowerCase(Locale.ROOT));
            if (uri.getPort() != -1) {
                sb.append(':').append(uri.getPort());
            }
        } else {
            sb.append(uri.getRawAuthority());
        }
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        int end = path.length();
        while (end > 0 && path.charAt(end - 1) == '/') {
            end--;
        }
        sb.append(path, 0, end);
        if (uri.getRawQuery() != null) {
            sb.append('?').append(uri.getRawQuery());
        }
        if (uri.getRawFragment() != null) {
            sb.append('#').append(uri.getRawFragment());
        }
        return sb.toString();
    }

    private static void validateRegistrationCard(AgentCard card, String url) {
        if (card == null || card.name() == null || !card.hasValidSkills()) {
            throw new IllegalStateException("Invalid Agent Card received from " + url);
        }
    }

    @Transactional
    public Agent persistRegisteredAgent(String agentUrl, AgentCard card, String embeddingVector) {
        validateRegistrationCard(card, agentUrl);
        Agent agent = new Agent();
        applyCard(agent, card);
        agent.setUrl(agentUrl);
        agent.setStatus("HEALTHY");

        Agent savedAgent = agentRepository.save(agent);

        saveSkills(savedAgent, card);

        if (embeddingVector != null) {
            try {
                agentRepository.updateEmbedding(savedAgent.getId(), embeddingVector);
            } catch (Exception e) {
                log.warn("Failed to update vector embedding for agent {}: {}", savedAgent.getId(), e.getMessage());
            }
        }

        return savedAgent;
    }

    @Transactional(propagation = Propagation.NEVER)
    public void refreshCard(Agent observed, AgentCard card) {
        if (card == null || card.name() == null || card.name().isBlank()
                || card.equals(observed.getAgentCard())) {
            return;
        }
        if (!card.hasValidSkills()) {
            log.warn("Skipping card refresh for agent {}: null skill or duplicate skill ID", observed.getId());
            return;
        }
        String vector = embeddingService.generateAgentEmbedding(card);
        if (vector == null) {
            throw new IllegalStateException("Agent embedding unavailable");
        }
        applicationContext.getBean(AgentRegistryService.class)
                .persistCardRefresh(observed.getId(), observed.getUrl(), observed.getLockVersion(), card, vector);
    }

    @Transactional
    public void persistCardRefresh(UUID id, String url, Long version, AgentCard card, String vector) {
        Agent agent = agentRepository.findByIdForUpdate(id).orElse(null);
        if (agent == null || !Objects.equals(url, agent.getUrl())
                || !Objects.equals(version, agent.getLockVersion()) || !card.hasValidSkills()) {
            return;
        }
        applyCard(agent, card);
        agentSkillRepository.deleteByAgentId(id);
        agentSkillRepository.flush();
        saveSkills(agent, card);
        agentRepository.updateEmbedding(id, vector);
    }

    private void applyCard(Agent agent, AgentCard card) {
        agent.setName(card.name());
        agent.setDescription(card.description());
        agent.setVersion(card.version());
        agent.setAgentCard(card);
    }

    private void saveSkills(Agent agent, AgentCard card) {
        if (!card.skills().isEmpty()) {
            List<AgentSkillEntity> skillEntities = card.skills().stream().map(s -> {
                AgentSkillEntity entity = new AgentSkillEntity();
                entity.setAgent(agent);
                boolean hasName = s.name() != null && !s.name().isBlank();
                String skillId = s.idOrNormalizedName();
                entity.setSkillId(skillId != null ? skillId : "unnamed_skill_" + UUID.randomUUID());
                entity.setName(hasName ? s.name() : "Unnamed Skill");
                entity.setDescription(s.description());
                entity.setTags(s.tags());
                return entity;
            }).toList();
            agentSkillRepository.saveAll(skillEntities);
        }
    }

    public List<Agent> findAll(int page, int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.min(Math.max(1, size), 100);
        return agentRepository.findAll(PageRequest.of(
                safePage,
                safeSize,
                Sort.by("name").ascending()
        )).getContent();
    }

    public List<Agent> findAll() {
        return findAll(0, 50);
    }

    public Agent findById(UUID id) {
        return agentRepository.findById(id)
                .orElseThrow(() -> new AgentNotFoundException("Agent not found with ID: " + id));
    }

    @Transactional
    public void unregister(UUID id) {
        // Serialize task admission and unregistration on the same parent row.
        // An absent agent remains an idempotent delete, including the existing event.
        agentRepository.findByIdForUpdate(id);
        if (taskRepository.existsByAgent_IdAndStateIn(id, List.of(TaskState.SUBMITTED, TaskState.WORKING))) {
            throw new IllegalStateException("Cannot unregister agent " + id + ": active tasks exist");
        }
        agentSkillRepository.deleteByAgentId(id);
        agentRepository.deleteById(id);
        eventPublisher.publishAgentStatusChanged(id, "UNREGISTERED");
    }
}
