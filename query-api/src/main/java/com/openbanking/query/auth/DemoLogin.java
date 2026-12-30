package com.openbanking.query.auth;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

/**
 * Stands in for the bank's login: pick a sample customer, get a token, no password.
 * For real use, delete this class and its login page, and set
 * spring.security.oauth2.resourceserver.jwt.issuer-uri to the bank's login. The queries stay the
 * same, as long as the token's subject is the customer's id.
 */
@RestController
public class DemoLogin {

    /** These ids match SeedRunner in ingestion-service. */
    private static final Map<String, String> CUSTOMERS = Map.of(
            "alex", "a1e00000-0000-0000-0000-000000000001",
            "sam", "5a300000-0000-0000-0000-000000000002");

    public record LoginRequest(String customer) {}

    private final JwtEncoder encoder;

    public DemoLogin(JwtEncoder encoder) {
        this.encoder = encoder;
    }

    @PostMapping("/demo/login")
    public Map<String, String> login(@RequestBody LoginRequest request) {
        String customerId = CUSTOMERS.getOrDefault(String.valueOf(request.customer()), "");
        if (customerId.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Unknown customer");
        }
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .subject(customerId)
                .issuedAt(now)
                .expiresAt(now.plus(Duration.ofHours(1)))
                .build();
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        return Map.of("token", encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue());
    }

    @Configuration
    static class Keys {

        /** A new key on every start, so there is no secret to store. A restart logs everyone out. */
        @Bean
        SecretKey demoKey() {
            byte[] key = new byte[32];
            new SecureRandom().nextBytes(key);
            return new SecretKeySpec(key, "HmacSHA256");
        }

        @Bean
        JwtEncoder jwtEncoder(SecretKey demoKey) {
            return new NimbusJwtEncoder(new ImmutableSecret<>(demoKey));
        }

        @Bean
        JwtDecoder jwtDecoder(SecretKey demoKey) {
            return NimbusJwtDecoder.withSecretKey(demoKey).build();
        }
    }
}
