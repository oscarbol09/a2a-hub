
package dev.a2ahub.mapping;

import dev.a2ahub.agent.Agent;
import dev.a2ahub.agent.AgentDiscoveryService;
import dev.a2ahub.agent.AgentResponse;
import dev.a2ahub.health.HealthCheckRepository;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class AgentResponseMapper {

    private final HealthCheckRepository healthCheckRepository;

    public AgentResponseMapper(HealthCheckRepository healthCheckRepository) {
        this.healthCheckRepository = healthCheckRepository;
    }

    public List<AgentResponse> toResponses(List<Agent> agents) {
        if (agents == null || agents.isEmpty()) {
            return List.of();
        }

        Map<UUID, Integer> latencyMap = fetchLatencies(agents);

        return agents.stream()
                .map(agent -> AgentResponse.fromEntity(
                        agent, null, latencyMap.get(agent.getId())
                ))
                .toList();
    }

    public List<AgentResponse> toScoredResponses(
            List<AgentDiscoveryService.ScoredAgent> agents) {
        if (agents == null || agents.isEmpty()) {
            return List.of();
        }

        List<Agent> agentList = agents.stream()
                .map(AgentDiscoveryService.ScoredAgent::agent)
                .toList();

        Map<UUID, Integer> latencyMap = fetchLatencies(agentList);

        return agents.stream()
                .map(result -> AgentResponse.fromEntity(
                        result.agent(),
                        result.similarityScore(),
                        latencyMap.get(result.agent().getId())
                ))
                .toList();
    }

    private Map<UUID, Integer> fetchLatencies(List<Agent> agents) {
        List<UUID> agentIds = agents.stream()
                .map(Agent::getId)
                .toList();

        return healthCheckRepository.findLatestLatenciesByAgentIds(agentIds)
                .stream()
                .filter(result -> result.getLatencyMs() != null)
                .collect(Collectors.toMap(
                        HealthCheckRepository.LatestLatencyProjection::getAgentId,
                        HealthCheckRepository.LatestLatencyProjection::getLatencyMs
                ));
    }
}
