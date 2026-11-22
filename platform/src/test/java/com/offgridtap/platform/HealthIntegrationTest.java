package com.offgridtap.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;

/**
 * The hosting platform restarts a container whose health check fails, and it can't send our
 * shared secrets. So each service answers one unauthenticated probe with UP/DOWN and nothing more:
 * no component details (they'd name the database and partner) and no other actuator routes
 * (env, beans, heapdump would leak configuration and secrets).
 */
class HealthIntegrationTest extends PlatformTestSupport {

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private static HttpResponse<String> get(String url) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private String platform(String path) {
        return "http://localhost:" + port + path;
    }

    @Test
    void platformLivenessIsOpenAndSaysOnlyUp() throws Exception {
        HttpResponse<String> res = get(platform("/actuator/health/liveness"));
        assertEquals(200, res.statusCode());
        assertTrue(res.body().contains("\"UP\""), res.body());
        assertFalse(res.body().contains("components"), res.body());
    }

    @Test
    void platformReadinessIsOpen() throws Exception {
        assertEquals(200, get(platform("/actuator/health/readiness")).statusCode());
    }

    @Test
    void platformHidesHealthDetails() throws Exception {
        HttpResponse<String> res = get(platform("/actuator/health"));
        assertEquals(200, res.statusCode());
        assertFalse(res.body().contains("components"), res.body());
        assertFalse(res.body().toLowerCase().contains("postgres"), res.body());
    }

    @Test
    void platformExposesNoOtherActuatorRoute() throws Exception {
        for (String path : new String[] {"/actuator", "/actuator/env", "/actuator/beans", "/actuator/heapdump"}) {
            assertEquals(404, get(platform(path)).statusCode(), path);
        }
    }

    @Test
    void bankHealthIsOpenWithoutTheToken() throws Exception {
        HttpResponse<String> res = get(bankUrl + "/actuator/health");
        assertEquals(200, res.statusCode());
        assertFalse(res.body().contains("components"), res.body());
    }
}
