// SPDX-FileCopyrightText: NOI Techpark <digital@noi.bz.it>
//
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.opendatahub.timeseries.bdp.writer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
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
 * role + Keycloak UMA) against an in-JVM fake Keycloak. Requests go through the
 * real servlet container and security filter chain.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@ContextConfiguration(classes = Application.class)
public class SecurityITTest extends WriterSetupTest {

    private static final String REALM = "test";
    private static final String CLIENT_ID = "odh-mobility-writer-development";
    private static final String UMA_URI = "bdp://station?origin=neogy&stationType=TestType&syncState=false&onlyActivation=false";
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
        r.add("authz.keycloak.authServerUrl", () -> issuer.substring(0, issuer.indexOf("/realms")));
        r.add("authz.keycloak.realm", () -> REALM);
        r.add("authz.keycloak.clientId", () -> CLIENT_ID);
        r.add("authz.keycloak.clientSecret", () -> "secret");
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

    // ---- UMA authorization on syncStations ----

    @Test
    public void adminCanSyncStations() throws Exception {
        assertEquals(201, syncStations("admin", List.of("ROLE_ADMIN"), "neogy", false));
    }

    @Test
    public void umaUserCanSyncMatchingResource() throws Exception {
        assertEquals(201, syncStations("uma-user", List.of(), "neogy", false));
    }

    @Test
    public void umaUserCannotSyncOtherOrigin() throws Exception {
        assertEquals(401, syncStations("uma-user", List.of(), "other", false));
    }

    @Test
    public void umaUserCannotSyncWithStateOrDifferentFlags() throws Exception {
        assertEquals(401, syncStations("uma-user", List.of(), "neogy", true));
    }

    @Test
    public void userWithoutAnyUmaPermissionIsForbidden() throws Exception {
        assertEquals(403, syncStations("nobody", List.of(), "neogy", false));
    }

    @Test
    public void umaUserCannotAccessOtherEndpoints() throws Exception {
        assertEquals(403, get("/json/stations", token(signingKey, issuer, "uma-user", List.of(), 300)));
    }

    private int syncStations(String sub, List<String> roles, String origin, boolean syncState) throws Exception {
        var body = JSON.writeValueAsString(List.of(Map.of("id", "s1", "name", "n", "stationType", "TestType", "origin", origin)));
        var req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/json/syncStations/TestType?onlyActivation=false&syncState=" + syncState))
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
        keycloak.createContext("/auth/realms/" + REALM + "/.well-known/uma2-configuration", ex -> reply(ex, 200, Map.of(
                "issuer", realmUrl,
                "token_endpoint", oidc + "/token",
                "resource_registration_endpoint", realmUrl + "/authz/protection/resource_set",
                "permission_endpoint", realmUrl + "/authz/protection/permission")));
        keycloak.createContext("/auth/realms/" + REALM + "/protocol/openid-connect/certs", ex -> {
            var set = new JWKSet(signingKey.toPublicJWK());
            replyRaw(ex, 200, set.toString());
        });
        // client credentials (PAT for protection API) and UMA ticket grant
        keycloak.createContext("/auth/realms/" + REALM + "/protocol/openid-connect/token", ex -> {
            String form = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (form.contains("client_credentials")) {
                reply(ex, 200, Map.of("access_token", fakeJwt("pat"), "token_type", "Bearer", "expires_in", 300));
                return;
            }
            String sub = subjectOf(ex.getRequestHeaders().getFirst("Authorization"));
            boolean permitted = "uma-user".equals(sub);
            if (!permitted) {
                reply(ex, 403, Map.of("error", "access_denied", "error_description", "not_authorized"));
            } else if (URLDecoder.decode(form, StandardCharsets.UTF_8).contains("response_mode=permissions")) {
                replyRaw(ex, 200, "[{\"rsid\":\"res-1\",\"rsname\":\"station\",\"scopes\":[\"write\"]}]");
            } else {
                reply(ex, 200, Map.of("access_token", fakeJwt("rpt"), "token_type", "Bearer", "expires_in", 300));
            }
        });
        keycloak.createContext("/auth/realms/" + REALM + "/authz/protection/resource_set", ex -> replyRaw(ex, 200,
                "[{\"_id\":\"res-1\",\"name\":\"station\",\"uris\":[\"" + UMA_URI + "\"]}]"));
    }

    private static String fakeJwt(String sub) throws java.io.IOException {
        try {
            return token(signingKey, issuer, sub, List.of(), 300);
        } catch (Exception e) {
            throw new java.io.IOException(e);
        }
    }

    private static String subjectOf(String authHeader) {
        try {
            return SignedJWT.parse(authHeader.substring("Bearer ".length())).getJWTClaimsSet().getSubject();
        } catch (Exception e) {
            return null;
        }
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
