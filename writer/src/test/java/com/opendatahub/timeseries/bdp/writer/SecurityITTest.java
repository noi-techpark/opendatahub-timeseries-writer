// SPDX-FileCopyrightText: NOI Techpark <digital@noi.bz.it>
//
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.opendatahub.timeseries.bdp.writer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.util.Date;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.opendatahub.timeseries.bdp.writer.writer.Application;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * End to end test of authentication (JWT validation) and authorization (ADMIN
 * role) against an in-JVM fake Keycloak. Requests go through the
 * real servlet container and security filter chain.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@ContextConfiguration(classes = Application.class)
public class SecurityITTest extends WriterSetupTest {

    private static final String REALM = "test";
    private static final String CLIENT_ID = "odh-mobility-writer-development";
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final HttpServer keycloak;
    private static final String issuer;
    private static final RSAKey signingKey;
    private static final RSAKey foreignKey;

    static {
        try {
            signingKey = newKey("signing");
            foreignKey = newKey("signing"); // same kid, different key material
            keycloak = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            String base = "http://localhost:" + keycloak.getAddress().getPort() + "/auth";
            issuer = base + "/realms/" + REALM;
            registerFakeKeycloak(base);
            keycloak.start();
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @AfterAll
    static void stopKeycloak() {
        keycloak.stop(0);
    }

    @DynamicPropertySource
    static void keycloakProperties(DynamicPropertyRegistry r) {
        r.add("spring.security.oauth2.client.provider.keycloak.issuer-uri", () -> issuer);
        r.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> issuer);
        r.add("auth.client.id", () -> CLIENT_ID);
    }

    @LocalServerPort
    int port;

    // ---- authentication ----

    @Test
    public void noTokenIsRejected() throws Exception {
        assertEquals(401, get("/json/stations", null));
    }

    @Test
    public void garbageTokenIsRejected() throws Exception {
        assertEquals(401, get("/json/stations", "not-a-jwt"));
    }

    @Test
    public void tokenSignedWithWrongKeyIsRejected() throws Exception {
        assertEquals(401, get("/json/stations", token(foreignKey, issuer, "alice", List.of("ROLE_ADMIN"), 300)));
    }

    @Test
    public void tokenFromWrongIssuerIsRejected() throws Exception {
        assertEquals(401, get("/json/stations", token(signingKey, "http://evil/realms/x", "alice", List.of("ROLE_ADMIN"), 300)));
    }

    @Test
    public void expiredTokenIsRejected() throws Exception {
        assertEquals(401, get("/json/stations", token(signingKey, issuer, "alice", List.of("ROLE_ADMIN"), -300)));
    }

    // ---- role based authorization ----

    @Test
    public void adminRoleHasAccess() throws Exception {
        assertEquals(200, get("/json/stations", token(signingKey, issuer, "admin", List.of("ROLE_ADMIN"), 300)));
    }

    @Test
    public void nonAdminIsForbidden() throws Exception {
        assertEquals(403, get("/json/stations", token(signingKey, issuer, "bob", List.of("SOMETHING"), 300)));
        assertEquals(403, get("/json/stations", token(signingKey, issuer, "bob", List.of(), 300)));
    }

    @Test
    public void adminRoleOnOtherClientIsForbidden() throws Exception {
        assertEquals(403, get("/json/stations", token(signingKey, issuer, "bob", "other-client", List.of("ROLE_ADMIN"), 300)));
    }

    @Test
    public void healthIsPublic() throws Exception {
        assertEquals(200, get("/actuator/health", null));
    }

    @Test
    public void syncStationsRequiresAdmin() throws Exception {
        assertEquals(201, syncStations("admin", List.of("ROLE_ADMIN")));
        assertEquals(403, syncStations("bob", List.of()));
    }

    private int syncStations(String sub, List<String> roles) throws Exception {
        var body = JSON.writeValueAsString(List.of(Map.of("id", "s1", "name", "n", "stationType", "TestType", "origin", "neogy")));
        var req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/json/syncStations/TestType"))
                .header("Authorization", "Bearer " + token(signingKey, issuer, sub, roles, 300))
                .header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString(body)).build();
        return HttpClient.newHttpClient().send(req, BodyHandlers.ofString()).statusCode();
    }

    private int get(String path, String token) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET();
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        return HttpClient.newHttpClient().send(b.build(), BodyHandlers.ofString()).statusCode();
    }

    // ---- token + fake keycloak helpers ----

    private static RSAKey newKey(String kid) throws Exception {
        var gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        KeyPair kp = gen.generateKeyPair();
        return new RSAKey.Builder((RSAPublicKey) kp.getPublic()).privateKey(kp.getPrivate()).keyID(kid).build();
    }

    private static String token(RSAKey key, String iss, String sub, List<String> roles, int validSeconds) throws Exception {
        return token(key, iss, sub, CLIENT_ID, roles, validSeconds);
    }

    private static String token(RSAKey key, String iss, String sub, String client, List<String> roles, int validSeconds) throws Exception {
        var now = System.currentTimeMillis();
        var claims = new JWTClaimsSet.Builder()
                .issuer(iss).subject(sub)
                .issueTime(new Date(now - 600_000))
                .expirationTime(new Date(now + validSeconds * 1000L))
                .claim("resource_access", Map.of(client, Map.of("roles", roles)))
                .build();
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
    }

    private static void registerFakeKeycloak(String base) {
        String realmUrl = base + "/realms/" + REALM;
        String oidc = realmUrl + "/protocol/openid-connect";
        keycloak.createContext("/auth/realms/" + REALM + "/.well-known/openid-configuration", ex -> reply(ex, 200, Map.of(
                "issuer", realmUrl,
                "authorization_endpoint", oidc + "/auth",
                "token_endpoint", oidc + "/token",
                "jwks_uri", oidc + "/certs",
                "userinfo_endpoint", oidc + "/userinfo",
                "subject_types_supported", List.of("public"),
                "id_token_signing_alg_values_supported", List.of("RS256"))));
        keycloak.createContext("/auth/realms/" + REALM + "/protocol/openid-connect/certs", ex -> {
            var set = new JWKSet(signingKey.toPublicJWK());
            replyRaw(ex, 200, set.toString());
        });
    }

    private static void reply(HttpExchange ex, int status, Object body) throws java.io.IOException {
        replyRaw(ex, status, JSON.writeValueAsString(body));
    }

    private static void replyRaw(HttpExchange ex, int status, String body) throws java.io.IOException {
        var bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }
}
