package dev.a2ahub.api;

import dev.a2ahub.agent.AgentDiscoveryService;
import dev.a2ahub.agent.AgentResponse;
import dev.a2ahub.mapping.AgentResponseMapper;

import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1")
public class DiscoveryController {

    private final AgentDiscoveryService discoveryService;
    private final AgentResponseMapper agentResponseMapper;

    public DiscoveryController(
            AgentDiscoveryService discoveryService,
            AgentResponseMapper agentResponseMapper
    ) {
        this.discoveryService = discoveryService;
        this.agentResponseMapper = agentResponseMapper;
    }

    @GetMapping("/discover")
    public List<AgentResponse> discoverAgents(
            @RequestParam(required = false) String skill,
            @RequestParam(required = false) String tag,
            @RequestParam(required = false) String capability,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size
    ) {
        return agentResponseMapper.toResponses(
                discoveryService.discover(skill, tag, capability, q, page, size)
        );
    }

    @GetMapping("/discover/semantic")
    public List<AgentResponse> discoverSemantic(
            @RequestParam String q,
            @RequestParam(defaultValue = "10") int limit
    ) {
        return agentResponseMapper.toScoredResponses(
                discoveryService.discoverSemanticWithScores(q, limit)
        );
    }

    @GetMapping("/skills")
    public List<AgentDiscoveryService.SkillSummary> getSkills() {
        return discoveryService.getDistinctSkills();
    }

    @GetMapping("/tags")
    public List<AgentDiscoveryService.TagSummary> getTags() {
        return discoveryService.getDistinctTags();
    }
}
