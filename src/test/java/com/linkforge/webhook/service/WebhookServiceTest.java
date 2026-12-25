package com.linkforge.webhook.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.linkforge.config.LinkForgeProperties;
import com.linkforge.security.AuthUser;
import com.linkforge.webhook.entity.WebhookEndpoint;
import com.linkforge.webhook.mapper.WebhookAggregateBufferMapper;
import com.linkforge.webhook.mapper.WebhookDeliveryMapper;
import com.linkforge.webhook.mapper.WebhookEndpointMapper;
import com.linkforge.webhook.support.WebhookSecretCipher;
import com.linkforge.webhook.support.WebhookTargetGuard;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P3-3: verifies {@link WebhookService} masks the decrypted plaintext signing secret
 * ({@code whsec_abcd****}) rather than slicing the {@code v1:} AES-GCM ciphertext prefix,
 * and falls back safely to {@code "****"} when the master key is absent or ciphertext is unreadable.
 */
class WebhookServiceTest {

    private static final String TEST_MASTER_KEY =
            Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes());

    private final WebhookEndpointMapper endpointMapper = mock(WebhookEndpointMapper.class);
    private final WebhookDeliveryMapper deliveryMapper = mock(WebhookDeliveryMapper.class);
    private final WebhookAggregateBufferMapper bufferMapper = mock(WebhookAggregateBufferMapper.class);
    private final WebhookAggregateFlusher aggregateFlusher = mock(WebhookAggregateFlusher.class);
    private final WebhookTargetGuard targetGuard = mock(WebhookTargetGuard.class);
    private final AuthUser user = new AuthUser(10L, 1L, "alice", null);

    private WebhookService serviceWithKey(String masterKey) {
        LinkForgeProperties props = new LinkForgeProperties();
        props.getWebhook().setEnabled(true);
        props.getWebhook().setSecretMasterKey(masterKey);
        WebhookSecretCipher cipher = new WebhookSecretCipher(props);
        return new WebhookService(
                endpointMapper, deliveryMapper, bufferMapper, aggregateFlusher,
                cipher, targetGuard, props, new ObjectMapper(), new SimpleMeterRegistry());
    }

    @Test
    void upsertAndGetMaskDecryptedPlaintextSecretNeverCiphertextPrefix() {
        WebhookService service = serviceWithKey(TEST_MASTER_KEY);
        when(endpointMapper.selectOne(any())).thenReturn(null);

        Map<String, Object> created = service.upsert(
                Map.of("url", "https://hooks.example.com/clicks", "enabled", true), user);

        String plaintext = (String) created.get("secret");
        String maskedOnCreate = (String) created.get("secretMasked");
        assertTrue(plaintext.startsWith("whsec_"));
        assertEquals(plaintext.substring(0, 10) + "****", maskedOnCreate);
        assertTrue(maskedOnCreate.startsWith("whsec_"));
        assertFalse(maskedOnCreate.startsWith("v1:"));
        assertNotEquals(plaintext, maskedOnCreate);

        ArgumentCaptor<WebhookEndpoint> savedCaptor = ArgumentCaptor.forClass(WebhookEndpoint.class);
        verify(endpointMapper).insert(savedCaptor.capture());
        WebhookEndpoint stored = savedCaptor.getValue();
        stored.setId(99L);
        assertTrue(stored.getSecret().startsWith("v1:"), "at-rest secret must still be AES-GCM ciphertext");

        when(endpointMapper.selectOne(any())).thenReturn(stored);
        Map<String, Object> fetched = service.get(user);
        assertEquals(maskedOnCreate, fetched.get("secretMasked"));
        assertFalse(fetched.containsKey("secret"), "GET must never return plaintext secret");
    }

    @Test
    void rotateSecretUpdatesMaskedPlaintextPrefix() {
        WebhookService service = serviceWithKey(TEST_MASTER_KEY);
        WebhookEndpoint existing = new WebhookEndpoint();
        existing.setId(5L);
        existing.setTenantId(1L);
        existing.setUrl("https://hooks.example.com/clicks");
        existing.setEnabled(true);
        existing.setDeliveryMode(WebhookEndpoint.MODE_PER_CLICK);
        existing.setCreatedAt(LocalDateTime.now());
        existing.setUpdatedAt(LocalDateTime.now());
        when(endpointMapper.selectOne(any())).thenReturn(existing);

        Map<String, Object> rotated = service.rotateSecret(user);
        String newSecret = (String) rotated.get("secret");
        String masked = (String) rotated.get("secretMasked");
        assertEquals(newSecret.substring(0, 10) + "****", masked);
        assertFalse(masked.startsWith("v1:"));
    }

    @Test
    void maskSecretFallsBackSafelyWhenMasterKeyMissingOrCiphertextUnreadable() {
        WebhookService noKeyService = serviceWithKey("");
        assertEquals("****", noKeyService.maskSecret("v1:dGVzdC1jaXBoZXJ0ZXh0"));

        WebhookService validKeyService = serviceWithKey(TEST_MASTER_KEY);
        assertEquals("****", validKeyService.maskSecret(null));
        assertEquals("****", validKeyService.maskSecret("legacy-unencrypted-or-corrupt"));
        assertEquals("****", validKeyService.maskSecret("v1:not-valid-base64!!!"));
    }
}
