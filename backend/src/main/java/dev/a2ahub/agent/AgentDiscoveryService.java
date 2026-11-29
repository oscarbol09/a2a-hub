package dev.a2ahub.agent;

import dev.a2ahub.vector.EmbeddingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@Transactional(readOnly = true)
public class AgentDiscoveryService {

    private static final Logger log = LoggerFactory.getLogger(AgentDiscoveryService.class);
    private final AgentRepository agentRepository;
    private final AgentSkillRepository agentSkillRepository;
    private final EmbeddingService embeddingService;

    public AgentDiscoveryService(AgentRepository agentRepository,
                                 AgentSkillRepository agentSkillRepository,
                                 EmbeddingService embeddingService) {
        this.agentRepository = agentRepository;
        this.agentSkillRepository = agentSkillRepository;
        this.embeddingService = embeddingService;
    }

    /**
     * Executes index-backed search across agents using PostgreSQL GIN and text matching.
     */
    public List<Agent> discover(String skill, String tag, String capability, String query, int page, int size) {
        return discoverIndexed(skill, tag, capability, query, page, size, false);
    }

    private List<Agent> discoverIndexed(String skill, String tag, String capability, String query,
                                        int page, int size, boolean activeOnly) {
        String cleanSkill = sanitizeLikeParam(skill);
        String cleanTag = sanitizeParam(tag);
        String cleanCapability = sanitizeParam(capability);
        String cleanQuery = sanitizeLikeParam(query);

        int safePage = Math.max(0, page);
        int safeSize = Math.min(Math.max(1, size), 100);
        Pageable pageable = PageRequest.of(safePage, safeSize);

        Page<Agent> resultPage = agentRepository.searchIndexedAgents(
                cleanSkill,
                cleanTag,
                cleanCapability,
                cleanQuery,
                activeOnly,
                pageable
        );

        return resultPage.getContent();
    }

    public List<Agent> discover(String skill, String tag, String capability, String query) {
        return discover(skill, tag, capability, query, 0, 50);
    }

    /**
     * Executes semantic vector search using pgvector cosine distance, returning agents paired with their similarity score.
     */
    public List<ScoredAgent> discoverSemanticWithScores(String query, int limit) {
        if (query == null || query.isBlank()) {
            return discoverIndexed(null, null, null, null, 0, limit, true).stream()
                    .map(a -> new ScoredAgent(a, null))
                    .toList();
        }

        int safeLimit = Math.min(Math.max(1, limit), 50);
        String queryVector = embeddingService.generateEmbedding(query);

        if (queryVector == null) {
            return discoverIndexed(null, null, null, query, 0, safeLimit, true).stream()
                    .map(a -> new ScoredAgent(a, null))
                    .toList();
        }

        try {
            List<AgentRepository.AgentWithScore> scoredResults = agentRepository.searchBySemanticEmbeddingWithScore(queryVector, safeLimit);
            if (scoredResults != null && !scoredResults.isEmpty()) {
                List<UUID> ids = scoredResults.stream().map(AgentRepository.AgentWithScore::getId).toList();
                Map<UUID, Agent> agentMap = agentRepository.findAllById(ids).stream()
                        .collect(Collectors.toMap(Agent::getId, Function.identity()));
                List<ScoredAgent> results = new ArrayList<>();
                for (AgentRepository.AgentWithScore s : scoredResults) {
                    Agent agent = agentMap.get(s.getId());
                    if (agent != null) {
                        Double rawScore = s.getSimilarityScore();
                        Double calibratedScore = rawScore == null ? null : Math.max(0.0, Math.min(1.0, rawScore));
                        results.add(new ScoredAgent(agent, calibratedScore));
                    }
                }
                if (!results.isEmpty()) {
                    return results;
                }
            }
        } catch (Exception e) {
            log.warn("pgvector search failed or no embeddings found: {}. Falling back to text search.", e.getMessage());
        }

        return discoverIndexed(null, null, null, query, 0, safeLimit, true).stream()
                .map(a -> new ScoredAgent(a, null))
                .toList();
    }

    /**
     * Executes semantic vector search using pgvector cosine distance.
     */
    public List<Agent> discoverSemantic(String query, int limit) {
        return discoverSemanticWithScores(query, limit).stream()
                .map(ScoredAgent::agent)
                .toList();
    }

    /**
     * Returns distinct skill catalog with aggregated agent associations.
     */
    public List<SkillSummary> getDistinctSkills() {
        List<AgentSkillRepository.SkillAgentProjection> allSkills = agentSkillRepository.findAllSkillProjections();
        Map<String, SkillSummaryBuilder> skillMap = new LinkedHashMap<>();

        for (AgentSkillRepository.SkillAgentProjection s : allSkills) {
            String key = s.skillId();
            if (key == null || key.isBlank()) {
                key = s.name();
            }
            if (key == null) continue;

            skillMap.computeIfAbsent(key, k -> new SkillSummaryBuilder(
                    k,
                    s.name(),
                    s.description()
            )).addProjection(s);
        }

        return skillMap.values().stream()
                .map(SkillSummaryBuilder::build)
                .sorted(Comparator.comparing(SkillSummary::name))
                .toList();
    }

    /**
     * Returns distinct tag frequency counts computed directly by PostgreSQL unnest aggregation.
     */
    public List<TagSummary> getDistinctTags() {
        List<AgentSkillRepository.TagCountProjection> projections = agentSkillRepository.findDistinctTagCounts();

        return projections.stream()
                .map(p -> new TagSummary(p.getTag(), p.getCount()))
                .toList();
    }

    private String sanitizeParam(String param) {
        if (param == null || param.isBlank()) {
            return null;
        }
        return param.trim();
    }

    private String sanitizeLikeParam(String param) {
        String clean = sanitizeParam(param);
        if (clean == null) return null;
        // Treat wildcard input literally, including the chosen escape character.
        return clean.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    public record SkillSummary(String skillId, String name, String description, List<String> tags, long agentCount, List<UUID> agentIds) {}
    public record TagSummary(String tag, long count) {}
    /** The score is absent when no vector similarity is available. */
    public record ScoredAgent(Agent agent, Double similarityScore) {}

    private static class SkillSummaryBuilder {
        private final String skillId;
        private final String name;
        private final String description;
        private final Set<String> tags = new HashSet<>();
        private final Set<UUID> agentIds = new HashSet<>();

        public SkillSummaryBuilder(String skillId, String name, String description) {
            this.skillId = skillId;
            this.name = name;
            this.description = description;
        }

        public void addProjection(AgentSkillRepository.SkillAgentProjection skill) {
            if (skill.tags() != null) {
                tags.addAll(skill.tags());
            }
            if (skill.agentId() != null) {
                agentIds.add(skill.agentId());
            }
        }

        public SkillSummary build() {
            return new SkillSummary(
                    skillId,
                    name != null ? name : skillId,
                    description,
                    new ArrayList<>(tags),
                    agentIds.size(),
                    new ArrayList<>(agentIds)
            );
        }
    }
}
