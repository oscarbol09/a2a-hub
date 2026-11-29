package dev.a2ahub.config;

import dev.a2ahub.security.SecurityProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.StompWebSocketEndpointRegistration;

import java.util.List;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageBuilder;
import org.mockito.ArgumentCaptor;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@DisplayName("WebSocketConfig Unit Tests")
class WebSocketConfigTest {

    @Test
    @DisplayName("Should configure broker prefixes for /topic and /app")
    void shouldConfigureMessageBroker() {
        SecurityProperties securityProperties = new SecurityProperties();
        WebSocketConfig config = new WebSocketConfig(securityProperties);

        MessageBrokerRegistry registry = mock(MessageBrokerRegistry.class);
        config.configureMessageBroker(registry);

        verify(registry).enableSimpleBroker("/topic");
        verify(registry).setApplicationDestinationPrefixes("/app");
    }

    @Test
    @DisplayName("Should register STOMP and SockJS endpoints with configured allowed origins")
    void shouldRegisterStompEndpointsWithConfiguredOrigins() {
        SecurityProperties securityProperties = new SecurityProperties();
        securityProperties.setAllowedOrigins(List.of("https://hub.example.com"));

        WebSocketConfig config = new WebSocketConfig(securityProperties);

        StompEndpointRegistry registry = mock(StompEndpointRegistry.class);
        StompWebSocketEndpointRegistration registration = mock(StompWebSocketEndpointRegistration.class);

        when(registry.addEndpoint(any())).thenReturn(registration);
        when(registration.setAllowedOriginPatterns(any(String[].class))).thenReturn(registration);
        when(registration.withSockJS()).thenReturn(null);

        config.registerStompEndpoints(registry);

        verify(registry).addEndpoint("/ws");
        verify(registry).addEndpoint("/ws/sockjs");
        verify(registration, times(2)).setAllowedOriginPatterns(new String[]{"https://hub.example.com"});
    }

    @Test
    @DisplayName("Should fallback to wildcard allowed origins when allowedOrigins is null or empty")
    void shouldFallbackToWildcardAllowedOrigins() {
        SecurityProperties securityProperties = new SecurityProperties();
        securityProperties.setAllowedOrigins(null);

        WebSocketConfig config = new WebSocketConfig(securityProperties);

        StompEndpointRegistry registry = mock(StompEndpointRegistry.class);
        StompWebSocketEndpointRegistration registration = mock(StompWebSocketEndpointRegistration.class);

        when(registry.addEndpoint(any())).thenReturn(registration);
        when(registration.setAllowedOriginPatterns(any(String[].class))).thenReturn(registration);
        when(registration.withSockJS()).thenReturn(null);

        config.registerStompEndpoints(registry);

        verify(registration, times(2)).setAllowedOriginPatterns(new String[]{"*"});
    }

    @Test
    @DisplayName("Should configure client inbound channel interceptor")
    void shouldConfigureClientInboundChannel() {
        SecurityProperties securityProperties = new SecurityProperties();
        WebSocketConfig config = new WebSocketConfig(securityProperties);

        org.springframework.messaging.simp.config.ChannelRegistration registration = mock(org.springframework.messaging.simp.config.ChannelRegistration.class);
        config.configureClientInboundChannel(registration);

        verify(registration).interceptors(any(org.springframework.messaging.support.ChannelInterceptor.class));
    }

    private static ChannelInterceptor inboundInterceptor(SecurityProperties props) {
        ChannelRegistration registration = mock(ChannelRegistration.class);
        new WebSocketConfig(props).configureClientInboundChannel(registration);
        ArgumentCaptor<ChannelInterceptor> captor = ArgumentCaptor.forClass(ChannelInterceptor.class);
        verify(registration).interceptors(captor.capture());
        return captor.getValue();
    }

    private static Message<byte[]> stompMessage(StompCommand command, Map<String, String> headers) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(command);
        headers.forEach(accessor::addNativeHeader);
        accessor.setLeaveMutable(true);
        return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }

    @Test
    void connectWithoutKeyIsAllowedWhenReadsArePublic() {
        SecurityProperties props = new SecurityProperties();
        props.setApiKey("configured-secret");
        props.setRequireAuthForReads(false);
        ChannelInterceptor interceptor = inboundInterceptor(props);
        Message<byte[]> message = stompMessage(StompCommand.CONNECT, Map.of());
        assertThat(interceptor.preSend(message, mock(MessageChannel.class))).isSameAs(message);
    }

    @Test
    void connectIsAuthenticatedWhenReadAuthIsRequired() {
        SecurityProperties props = new SecurityProperties();
        props.setApiKey("configured-secret");
        props.setRequireAuthForReads(true);
        ChannelInterceptor interceptor = inboundInterceptor(props);
        MessageChannel channel = mock(MessageChannel.class);

        for (Map<String, String> headers : List.of(Map.<String, String>of(),
                Map.of("X-API-Key", "wrong"),
                Map.of("Authorization", "Bearer wrong"))) {
            Message<byte[]> message = stompMessage(StompCommand.CONNECT, headers);
            assertThatThrownBy(() -> interceptor.preSend(message, channel))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Unauthorized");
        }

        for (Map<String, String> headers : List.of(
                Map.of("X-API-Key", "configured-secret"),
                Map.of("Authorization", "Bearer configured-secret"))) {
            Message<byte[]> message = stompMessage(StompCommand.CONNECT, headers);
            assertThat(interceptor.preSend(message, channel)).isSameAs(message);
        }
    }

    @Test
    void noConfiguredKeyLeavesConnectOpenEvenWhenReadAuthIsRequested() {
        SecurityProperties props = new SecurityProperties();
        props.setRequireAuthForReads(true);
        Message<byte[]> message = stompMessage(StompCommand.CONNECT, Map.of());
        assertThat(inboundInterceptor(props).preSend(message, mock(MessageChannel.class))).isSameAs(message);
    }

    @Test
    void authenticationCheckDoesNotRejectNonConnectFrames() {
        SecurityProperties props = new SecurityProperties();
        props.setApiKey("configured-secret");
        props.setRequireAuthForReads(true);
        Message<byte[]> message = stompMessage(StompCommand.SUBSCRIBE, Map.of());
        assertThat(inboundInterceptor(props).preSend(message, mock(MessageChannel.class))).isSameAs(message);
    }
}
