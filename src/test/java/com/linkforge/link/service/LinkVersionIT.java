package com.linkforge.link.service;

import com.linkforge.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class LinkVersionIT extends AbstractIntegrationTest {
    @SpyBean
    private LinkVersionHistory history;

    @Test
    void rollbackCreatesVersionThreeAndKeepsBothEarlierSnapshots() throws Exception {
        String token = registerForToken();
        String path = linkPath(token);
        String otherTenant = registerForToken();
        var v1 = body(get(path + "/versions/1", token)).path("data");
        assertEquals("CREATE", v1.path("operation").asText());
        assertTrue(v1.path("actorId").asLong() > 0);
        assertTrue(v1.path("recordedAt").isTextual());
        assertEquals(404, get(path + "/versions/1", otherTenant).getStatusCode().value());
        assertEquals(404, postJson(path + "/versions/1/rollback", "{\"expectedVersion\":1}", otherTenant)
                .getStatusCode().value());

        var edited = patchJson(path, """
                {"expectedVersion":1,"originalUrl":"https://example.com/second",
                 "variants":[{"key":"A","url":"https://example.com/two","weight":3}],
                 "accessPassword":"current-password"}
                """, token);
        assertEquals(200, edited.getStatusCode().value(), edited.getBody());
        assertEquals(2, body(edited).path("data").path("version").asLong());
        var v2 = body(get(path + "/versions/2", token)).path("data");
        assertEquals(3, v2.path("variants").get(0).path("weight").asInt());
        assertEquals(409, postJson(path + "/versions/1/rollback", "{\"expectedVersion\":1}", token)
                .getStatusCode().value());

        var rolledBack = postJson(path + "/versions/1/rollback", "{\"expectedVersion\":2}", token);
        assertEquals(200, rolledBack.getStatusCode().value(), rolledBack.getBody());
        var current = body(rolledBack).path("data");
        assertEquals(3, current.path("version").asLong());
        assertTrue(current.path("passwordProtected").asBoolean());
        assertEquals(401, head(path.replace("/api/links", "/r")).getStatusCode().value());
        var v3 = body(get(path + "/versions/3", token)).path("data");
        assertEquals(v1.path("originalUrl"), v3.path("originalUrl"));
        assertEquals(v1.path("variants"), v3.path("variants"));
        assertEquals(1, v3.path("sourceVersion").asLong());
        assertEquals("ROLLBACK", v3.path("operation").asText());
        assertEquals(v1, body(get(path + "/versions/1", token)).path("data"));
        assertEquals(v2, body(get(path + "/versions/2", token)).path("data"));
        assertEquals(2, body(get(path + "/versions?beforeVersion=3", token)).path("data").size());

        assertEquals(200, postJson(path + "/disable", "{}", token).getStatusCode().value());
        var whileDisabled = postJson(path + "/versions/2/rollback", "{\"expectedVersion\":4}", token);
        assertEquals(200, whileDisabled.getStatusCode().value(), whileDisabled.getBody());
        assertEquals(0, body(whileDisabled).path("data").path("status").asInt(-1));
        assertEquals(404, get(path.replace("/api/links", "/r"), null).getStatusCode().value());
    }

    @Test
    void historyWriteFailureRollsBackTheLinkAndVariantWrites() throws Exception {
        String token = registerForToken();
        String path = linkPath(token);
        String code = path.substring(path.lastIndexOf('/') + 1);
        doThrow(new DataIntegrityViolationException("history write rejected"))
                .when(history).append(argThat(link -> code.equals(link.getCode())),
                        any(), anyLong(), eq(LinkVersionHistory.Operation.PATCH), isNull());
        var rejected = patchJson(path, """
                {"expectedVersion":1,"originalUrl":"https://example.com/second",
                 "variants":[{"key":"B","url":"https://example.com/two","weight":3}]}
                """, token);
        assertEquals(500, rejected.getStatusCode().value(), rejected.getBody());
        var current = body(get(path, token)).path("data");
        assertEquals(1, current.path("version").asLong());
        assertEquals("https://example.com/first", current.path("originalUrl").asText());
        assertEquals("A", current.path("variants").get(0).path("key").asText());
        assertEquals(404, get(path + "/versions/2", token).getStatusCode().value());
    }

    private String linkPath(String token) throws Exception {
        var response = postJson("/api/links", """
                {"originalUrl":"https://example.com/first",
                 "variants":[{"key":"A","url":"https://example.com/one","weight":1}]}
                """, token);
        assertEquals(200, response.getStatusCode().value(), response.getBody());
        return "/api/links/" + body(response).path("data").path("code").asText();
    }
}
