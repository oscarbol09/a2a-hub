package dev.a2ahub.agent;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.ZonedDateTime;
import java.util.UUID;

public record AgentResponse(
        UUID id,
        String name,
        String description,
        String url,
        String version,
        String providerName,
        String status,
        String authType,
        AgentCard agentCard,
        ZonedDateTime registeredAt,
        ZonedDateTime lastSeenAt,
        @JsonInclude(JsonInclude.Include.NON_NULL) Double similarityScore,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer latencyMs
) {

    public static AgentResponse fromEntity(Agent agent) {
        return fromEntity(agent, null, null);
    }

    public static AgentResponse fromEntity(Agent agent, Double similarityScore) {
        return fromEntity(agent, similarityScore, null);
    }

    public static AgentResponse fromEntity(
            Agent agent,
            Double similarityScore,
            Integer latencyMs
    ) {
        if (agent == null) {
            return null;
        }

        return new AgentResponse(
                agent.getId(),
                agent.getName(),
                agent.getDescription(),
                agent.getUrl(),
                agent.getVersion(),
                agent.getProviderName(),
                agent.getStatus(),
                agent.getAuthType(),
                agent.getAgentCard(),
                agent.getRegisteredAt(),
                agent.getLastSeenAt(),
                similarityScore,
                latencyMs
        );
    }
}
