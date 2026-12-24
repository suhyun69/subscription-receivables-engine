package com.example.subscription.e2e;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;

/** 외부 인증을 대신해 토큰에 서명하고 공개 키를 HTTP로 내준다. 키는 실행할 때마다 새로 만들고 저장하지 않는다. */
final class Identity {

    /** 공개 키 목록에 없는 키로 서명한다. */
    static final RSAKey UNKNOWN_KEY = key("unknown");

    private static final RSAKey KEY = key("e2e");
    private static final HttpServer SERVER = start();

    private Identity() {
    }

    static String jwkSetUri() {
        return "http://127.0.0.1:" + SERVER.getAddress().getPort() + "/jwks";
    }

    static String token(User user) {
        return token(user, KEY, Instant.now().plusSeconds(600));
    }

    static String token(User user, RSAKey key, Instant expiresAt) {
        var claims = new JWTClaimsSet.Builder().subject(user.name()).claim("roles", user.roles())
                .claim("customer_id", user.customerId()).expirationTime(Date.from(expiresAt)).build();
        var token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
        try {
            token.sign(new RSASSASigner(key));
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
        return token.serialize();
    }

    static RSAKey signingKey() {
        return KEY;
    }

    private static RSAKey key(String id) {
        try {
            return new RSAKeyGenerator(2048).keyID(id).generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static HttpServer start() {
        byte[] keys = new JWKSet(KEY.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
        try {
            var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/jwks", exchange -> {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, keys.length);
                try (var body = exchange.getResponseBody()) {
                    body.write(keys);
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** @param customerId 고객이 아니면 {@code null} */
    record User(String name, String customerId, List<String> roles) {

        static User staff(String name, String... roles) {
            return new User(name, null, List.of(roles));
        }

        static User customer(String customerId) {
            return new User("customer-" + customerId, customerId, List.of("CUSTOMER"));
        }
    }
}
