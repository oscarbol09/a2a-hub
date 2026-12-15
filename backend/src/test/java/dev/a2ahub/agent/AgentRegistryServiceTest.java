package dev.a2ahub.agent;

import dev.a2ahub.events.AgentEventPublisher;
import dev.a2ahub.security.SsrfValidator;
import dev.a2ahub.task.TaskState;
import dev.a2ahub.vector.EmbeddingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("AgentRegistryService Unit Tests")
class AgentRegistryServiceTest {

    @Mock
    private AgentRepository agentRepository;

    @Mock
    private AgentSkillRepository agentSkillRepository;

    @Mock
    private dev.a2ahub.task.TaskRepository taskRepository;

    @Mock
    private SsrfValidator ssrfValidator;

    @Mock
    private EmbeddingService embeddingService;

    @Mock
    private AgentEventPublisher eventPublisher;

    @Mock
    private RestClient.Builder restClientBuilder;

    @Mock
    private RestClient restClient;

    @Mock
    @SuppressWarnings("rawtypes")
    private RestClient.RequestHeadersUriSpec requestHeadersUriSpec;

    @Mock
    private RestClient.ResponseSpec responseSpec;

    @Captor
    private ArgumentCaptor<List<AgentSkillEntity>> savedSkills;

    private AgentRegistryService agentRegistryService;

    @BeforeEach
    void setUp() {
        when(restClientBuilder.build()).thenReturn(restClient);
        org.springframework.context.ApplicationContext applicationContext = org.mockito.Mockito.mock(org.springframework.context.ApplicationContext.class);
        agentRegistryService = new AgentRegistryService(
                agentRepository,
                agentSkillRepository,
                taskRepository,
                ssrfValidator,
                embeddingService,
                eventPublisher,
                restClientBuilder,
                applicationContext
        );
        lenient().when(applicationContext.getBean(AgentRegistryService.class)).thenReturn(agentRegistryService);
    }

    @Test
    void refreshesChangedSkillsAndEmbeddingWithoutRepointingTheAgent() {
        Agent agent = registeredAgent();
        var skill = new AgentCard.Skill("search", "Search", "Find docs", List.of("docs"));
        AgentCard card = new AgentCard("Docs", "Changed", "https://other.example", "2",
                List.of(skill), Map.of(), List.of());
        when(embeddingService.generateAgentEmbedding(card)).thenReturn("[0.1]");
        when(agentRepository.findByIdForUpdate(agent.getId())).thenReturn(Optional.of(agent));

        agentRegistryService.refreshCard(agent, card);

        assertThat(agent.getAgentCard()).isEqualTo(card);
        assertThat(agent.getUrl()).isEqualTo("https://registered.example");
        assertThat(agent.getName()).isEqualTo("Docs");
        assertThat(agent.getVersion()).isEqualTo("2");
        assertThat(agent.getDescription()).isEqualTo("Changed");
        var order = inOrder(embeddingService, agentRepository, agentSkillRepository);
        order.verify(embeddingService).generateAgentEmbedding(card);
        order.verify(agentRepository).findByIdForUpdate(agent.getId());
        order.verify(agentSkillRepository).deleteByAgentId(agent.getId());
        order.verify(agentSkillRepository).flush();
        order.verify(agentSkillRepository).saveAll(savedSkills.capture());
        assertThat(savedSkills.getValue()).extracting(AgentSkillEntity::getSkillId).containsExactly("search");
        order.verify(agentRepository).updateEmbedding(agent.getId(), "[0.1]");
    }

    @Test
    void skipsUnchangedCardsAndDiscardsAnUpdateIfTheRegistrationChanged() {
        Agent observed = registeredAgent();
        agentRegistryService.refreshCard(observed, observed.getAgentCard());
        verifyNoInteractions(embeddingService, agentSkillRepository, agentRepository);

        Agent newer = registeredAgent();
        newer.setId(observed.getId());
        newer.setLockVersion(3L);
        var change = new AgentCard("Changed", null, null, "2", List.of(), Map.of(), List.of());
        when(embeddingService.generateAgentEmbedding(change)).thenReturn("[0.2]");
        when(agentRepository.findByIdForUpdate(observed.getId())).thenReturn(Optional.of(newer));
        agentRegistryService.refreshCard(observed, change);
        assertThat(newer.getName()).isEqualTo("Original");
        verifyNoInteractions(agentSkillRepository);
        verify(agentRepository, never()).updateEmbedding(any(), any());
    }

    @Test
    void skipsEmbeddingWhenOnlyTheRepresentationOfEmptyTagsChanges() {
        Agent agent = registeredAgent();
        var skill = new AgentCard.Skill("search", "Search", null, List.of());
        agent.setAgentCard(new AgentCard("Original", null, null, "1", List.of(skill), null, null));
        var remote = new AgentCard("Original", null, null, "1",
                List.of(new AgentCard.Skill("search", "Search", null, null)), null, null);

        agentRegistryService.refreshCard(agent, remote);

        verifyNoInteractions(embeddingService, agentRepository, agentSkillRepository);
    }

    static Stream<AgentCard> malformedCards() {
        var search = new AgentCard.Skill("doc_search", "Search", null, List.of());
        return Stream.of(
                Arrays.asList(search, null),
                List.of(search, new AgentCard.Skill("doc_search", "Other", null, null)),
                List.of(search, new AgentCard.Skill(" ", "Doc Search", null, null))
        ).map(skills -> new AgentCard("Changed", null, null, "2", skills, null, null));
    }

    @ParameterizedTest
    @MethodSource("malformedCards")
    void rejectsMalformedRegistrationBeforeEmbeddingOrSaving(AgentCard card) {
        stubAgentCardFetch(card);

        assertThatThrownBy(() -> agentRegistryService.register("https://registered.example"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Invalid Agent Card");

        verify(agentRepository, never()).save(any());
        verifyNoInteractions(embeddingService, agentSkillRepository, eventPublisher);
    }

    @ParameterizedTest
    @MethodSource("malformedCards")
    void rejectsMalformedSkillsAtTheRegistrationTransactionBoundary(AgentCard card) {
        assertThatThrownBy(() -> agentRegistryService.persistRegisteredAgent("https://registered.example", card, "[0.4]"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Invalid Agent Card");

        verifyNoInteractions(agentRepository, agentSkillRepository);
    }

    @ParameterizedTest
    @MethodSource("malformedCards")
    void skipsMalformedRefreshBeforeGeneratingAnEmbedding(AgentCard card) {
        Agent agent = registeredAgent();

        agentRegistryService.refreshCard(agent, card);

        verifyNoInteractions(embeddingService, agentRepository, agentSkillRepository);
    }

    @ParameterizedTest
    @MethodSource("malformedCards")
    void malformedSkillsCannotReplaceTheLastGoodCard(AgentCard card) {
        Agent agent = registeredAgent();
        AgentCard previous = agent.getAgentCard();
        when(agentRepository.findByIdForUpdate(agent.getId())).thenReturn(Optional.of(agent));

        agentRegistryService.persistCardRefresh(agent.getId(), agent.getUrl(), agent.getLockVersion(), card, "[0.4]");

        assertThat(agent.getAgentCard()).isSameAs(previous);
        assertThat(agent.getName()).isEqualTo("Original");
        verifyNoInteractions(agentSkillRepository);
        verify(agentRepository, never()).updateEmbedding(any(), any());
    }

    @Test
    void discardsRefreshWhenAgentWasRemovedDuringEmbedding() {
        Agent observed = registeredAgent();
        when(agentRepository.findByIdForUpdate(observed.getId())).thenReturn(Optional.empty());

        agentRegistryService.persistCardRefresh(observed.getId(), observed.getUrl(), observed.getLockVersion(),
                new AgentCard("Changed", null, null, "2", List.of(), null, null), "[0.4]");

        verify(agentRepository).findByIdForUpdate(observed.getId());
        verifyNoMoreInteractions(agentRepository);
        verifyNoInteractions(agentSkillRepository);
    }

    @Test
    void discardsRefreshWhenUrlChangedEvenWithTheSameLockVersion() {
        Agent agent = registeredAgent();
        AgentCard previous = agent.getAgentCard();
        when(agentRepository.findByIdForUpdate(agent.getId())).thenReturn(Optional.of(agent));

        agentRegistryService.persistCardRefresh(agent.getId(), "https://old.example", agent.getLockVersion(),
                new AgentCard("Changed", null, null, "2", List.of(), null, null), "[0.4]");

        assertThat(agent.getAgentCard()).isSameAs(previous);
        assertThat(agent.getName()).isEqualTo("Original");
        verifyNoInteractions(agentSkillRepository);
        verify(agentRepository, never()).updateEmbedding(any(), any());
    }

    @Test
    void refreshClearsRemovedSkillsEvenWhenTheVersionDidNotChange() {
        Agent agent = registeredAgent();
        var card = new AgentCard("Original", "Revised", null, "1", List.of(), Map.of(), List.of());
        when(embeddingService.generateAgentEmbedding(card)).thenReturn("[0.3]");
        when(agentRepository.findByIdForUpdate(agent.getId())).thenReturn(Optional.of(agent));

        agentRegistryService.refreshCard(agent, card);

        assertThat(agent.getDescription()).isEqualTo("Revised");
        verify(agentSkillRepository).deleteByAgentId(agent.getId());
        verify(agentSkillRepository, never()).saveAll(anyList());
        verify(agentRepository).updateEmbedding(agent.getId(), "[0.3]");
    }

    @Test
    void missingEmbeddingLeavesTheOriginalCardAndSkillsForTheNextProbe() {
        Agent agent = registeredAgent();
        var card = new AgentCard("Changed", null, null, "2", List.of(), Map.of(), List.of());

        assertThatThrownBy(() -> agentRegistryService.refreshCard(agent, card))
                .isInstanceOf(IllegalStateException.class);

        assertThat(agent.getAgentCard().name()).isEqualTo("Original");
        verifyNoInteractions(agentRepository, agentSkillRepository);
    }

    private Agent registeredAgent() {
        Agent agent = new Agent();
        agent.setName("Original");
        agent.setUrl("https://registered.example");
        agent.setLockVersion(2L);
        agent.setAgentCard(new AgentCard("Original", null, null, "1", List.of(), Map.of(), List.of()));
        return agent;
    }

    @Test
    @DisplayName("Should reject registration if agent URL is already registered")
    void shouldRejectDuplicateAgentUrl() {
        String url = "https://agent.example.com";
        when(agentRepository.existsByUrl(url)).thenReturn(true);

        assertThatThrownBy(() -> agentRegistryService.register(url))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("already registered");

        verify(agentRepository, never()).save(any());
        verify(ssrfValidator, never()).validateSafeRemoteUrl(any());
    }

    @Test
    @DisplayName("Should validate SSRF before registering, save normalized skills, and persist embedding")
    @SuppressWarnings("unchecked")
    void shouldRegisterAgentAndExtractSkills() {
        String url = "https://weather.example.com";
        when(agentRepository.existsByUrl(url)).thenReturn(false);
        doNothing().when(ssrfValidator).validateSafeRemoteUrl(url);

        AgentCard.Skill skill = new AgentCard.Skill("get_weather", "Get Weather", "Fetches current weather", List.of("weather", "forecast"));
        AgentCard card = new AgentCard("Weather Agent", "Weather bot", url, "1.0.0", List.of(skill), Map.of(), List.of("JSON-RPC"));

        when(restClient.get()).thenReturn(requestHeadersUriSpec);
        when(requestHeadersUriSpec.uri(any(URI.class))).thenReturn(requestHeadersUriSpec);
        when(requestHeadersUriSpec.retrieve()).thenReturn(responseSpec);
        when(responseSpec.body(AgentCard.class)).thenReturn(card);

        Agent savedAgent = new Agent();
        UUID agentId = UUID.randomUUID();
        savedAgent.setId(agentId);
        savedAgent.setName(card.name());
        savedAgent.setUrl(url);

        when(agentRepository.save(any(Agent.class))).thenReturn(savedAgent);
        when(embeddingService.generateAgentEmbedding(card)).thenReturn("[0.1,0.2]");

        Agent result = agentRegistryService.register(url);

        assertThat(result).isNotNull();
        assertThat(result.getName()).isEqualTo("Weather Agent");
        verify(ssrfValidator).validateSafeRemoteUrl(url);
        verify(agentRepository).save(any(Agent.class));
        verify(agentSkillRepository).saveAll(anyList());
        verify(embeddingService).generateAgentEmbedding(card);
        verify(agentRepository).updateEmbedding(agentId, "[0.1,0.2]");
        verify(eventPublisher).publishAgentRegistered(savedAgent);
    }

    @Test
    void shouldRegisterAgentUnderNormalizedUrl() {
        String url = "HTTP://Weather.Example.COM:8081/";
        String normalized = "http://weather.example.com:8081";
        AgentCard card = new AgentCard("Weather Agent", "Weather bot", normalized, "1.0.0", List.of(), Map.of(), List.of());
        stubAgentCardFetch(card);
        when(agentRepository.save(any(Agent.class))).thenAnswer(invocation -> invocation.getArgument(0));

        Agent result = agentRegistryService.register(url);

        assertThat(result.getUrl()).isEqualTo(normalized);
        verify(agentRepository).existsByUrl(normalized);
        verify(ssrfValidator).validateSafeRemoteUrl(normalized);
        verify(requestHeadersUriSpec).uri(URI.create(normalized + "/.well-known/agent-card.json"));
    }

    @Test
    void shouldRejectSameEndpointWrittenDifferently() {
        when(agentRepository.existsByUrl("https://agent.example.com")).thenReturn(true);

        for (String url : List.of("https://agent.example.com/", "HTTPS://AGENT.example.com", " https://agent.example.com// ")) {
            assertThatThrownBy(() -> agentRegistryService.register(url))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("already registered");
        }
        verify(agentRepository, never()).save(any());
    }

    @Test
    void shouldKeepPathCaseAndQueryWhenNormalizing() {
        String normalized = "https://gateway.example.com/Agents/Weather?v=A";
        AgentCard card = new AgentCard("Weather Agent", "Weather bot", normalized, "1.0.0", List.of(), Map.of(), List.of());
        stubAgentCardFetch(card);
        when(agentRepository.save(any(Agent.class))).thenAnswer(invocation -> invocation.getArgument(0));

        Agent result = agentRegistryService.register("https://Gateway.Example.com/Agents/Weather/?v=A");

        assertThat(result.getUrl()).isEqualTo(normalized);
    }

    @Test
    void shouldReturnConflictWhenConcurrentRegistrationWinsTheUniqueUrl() {
        String url = "https://agent.example.com";
        AgentCard card = new AgentCard("Agent", "Example", url, "1.0.0", List.of(), Map.of(), List.of());
        stubAgentCardFetch(card);
        when(agentRepository.existsByUrl(url)).thenReturn(false, true);
        when(agentRepository.save(any(Agent.class)))
                .thenThrow(new DataIntegrityViolationException("duplicate key value violates unique constraint \"agents_url_key\""));

        assertThatThrownBy(() -> agentRegistryService.register(url))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already registered");
        verify(eventPublisher, never()).publishAgentRegistered(any());
    }

    @Test
    void shouldRethrowIntegrityViolationNotCausedByDuplicateUrl() {
        String url = "https://agent.example.com";
        AgentCard card = new AgentCard("Agent", "Example", url, "1.0.0", List.of(), Map.of(), List.of());
        stubAgentCardFetch(card);
        DataIntegrityViolationException failure = new DataIntegrityViolationException("value too long");
        when(agentRepository.save(any(Agent.class))).thenThrow(failure);

        assertThatThrownBy(() -> agentRegistryService.register(url)).isSameAs(failure);
    }

    @SuppressWarnings("unchecked")
    private void stubAgentCardFetch(AgentCard card) {
        when(restClient.get()).thenReturn(requestHeadersUriSpec);
        when(requestHeadersUriSpec.uri(any(URI.class))).thenReturn(requestHeadersUriSpec);
        when(requestHeadersUriSpec.retrieve()).thenReturn(responseSpec);
        when(responseSpec.body(AgentCard.class)).thenReturn(card);
    }

    @Test
    @ResourceLock(Resources.LOCALE)
    void shouldPersistUnnamedSkillsWithDistinctIdsAndNormalizeNamedSkills() {
        String url = "https://agent.example.com";
        AgentCard card = new AgentCard("Agent", "Example", url, "1.0.0", List.of(
                new AgentCard.Skill(null, null, "First skill", List.of("first")),
                new AgentCard.Skill(" ", " ", "Second skill", null),
                new AgentCard.Skill(null, "INDEX Search", null, null)
        ), Map.of(), List.of());
        when(agentRepository.save(any(Agent.class))).thenAnswer(invocation -> invocation.getArgument(0));

        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr"));
            agentRegistryService.persistRegisteredAgent(url, card, null);
        } finally {
            Locale.setDefault(previous);
        }

        verify(agentSkillRepository).saveAll(savedSkills.capture());
        assertThat(savedSkills.getValue()).extracting(AgentSkillEntity::getName)
                .containsExactly("Unnamed Skill", "Unnamed Skill", "INDEX Search");
        assertThat(savedSkills.getValue()).extracting(AgentSkillEntity::getSkillId)
                .doesNotContainNull().doesNotHaveDuplicates().endsWith("index_search");
        assertThat(savedSkills.getValue().getFirst().getTags()).containsExactly("first");
    }

    @Test
    @DisplayName("Should successfully find agent by ID")
    void shouldFindAgentById() {
        UUID id = UUID.randomUUID();
        Agent agent = new Agent();
        agent.setId(id);
        agent.setName("WeatherAgent");

        when(agentRepository.findById(id)).thenReturn(Optional.of(agent));

        Agent result = agentRegistryService.findById(id);

        assertThat(result).isNotNull();
        assertThat(result.getName()).isEqualTo("WeatherAgent");
        verify(agentRepository).findById(id);
    }

    @Test
    @DisplayName("Should throw when finding non-existent agent by ID")
    void shouldThrowWhenAgentNotFound() {
        UUID id = UUID.randomUUID();
        when(agentRepository.findById(id)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> agentRegistryService.findById(id))
                .isInstanceOf(AgentNotFoundException.class)
                .hasMessageContaining("Agent not found with ID");
    }

    @Test
    @DisplayName("Should successfully list all registered agents with pagination")
    void shouldListAllAgents() {
        Agent a1 = new Agent();
        a1.setName("Agent 1");
        Agent a2 = new Agent();
        a2.setName("Agent 2");

        when(agentRepository.findAll(any(Pageable.class))).thenReturn(new PageImpl<>(List.of(a1, a2)));

        List<Agent> results = agentRegistryService.findAll(0, 50);

        assertThat(results).hasSize(2);
        verify(agentRepository).findAll(any(Pageable.class));
    }

    @Test
    @DisplayName("Should unregister agent without deleting historical tasks")
    void shouldUnregisterAgent() {
        UUID id = UUID.randomUUID();
        doNothing().when(agentSkillRepository).deleteByAgentId(id);
        doNothing().when(agentRepository).deleteById(id);

        agentRegistryService.unregister(id);

        var order = inOrder(agentRepository, taskRepository, agentSkillRepository);
        order.verify(agentRepository).findByIdForUpdate(id);
        order.verify(taskRepository).existsByAgent_IdAndStateIn(id, List.of(TaskState.SUBMITTED, TaskState.WORKING));
        order.verify(agentSkillRepository).deleteByAgentId(id);
        order.verify(agentRepository).deleteById(id);
        verify(taskRepository, never()).deleteByAgentId(id);
        verify(eventPublisher).publishAgentStatusChanged(id, "UNREGISTERED");
    }

    @Test
    void shouldRejectUnregistrationBeforeAnyCleanupWhenActiveTasksExist() {
        UUID id = UUID.randomUUID();
        when(taskRepository.existsByAgent_IdAndStateIn(id, List.of(TaskState.SUBMITTED, TaskState.WORKING)))
                .thenReturn(true);

        assertThatThrownBy(() -> agentRegistryService.unregister(id))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("active tasks");

        verify(agentRepository).findByIdForUpdate(id);
        verify(agentRepository, never()).deleteById(any());
        verify(taskRepository, never()).deleteByAgentId(any());
        verifyNoInteractions(agentSkillRepository, eventPublisher);
    }

    @Test
    void shouldKeepMissingAgentDeletionIdempotentAndPublishExistingEvent() {
        UUID id = UUID.randomUUID();
        when(agentRepository.findByIdForUpdate(id)).thenReturn(Optional.empty());

        agentRegistryService.unregister(id);

        verify(agentRepository).deleteById(id);
        verify(taskRepository, never()).deleteByAgentId(any());
        verify(eventPublisher).publishAgentStatusChanged(id, "UNREGISTERED");
    }
}
