/*
 * This file is part of Imagey.
 *
 * Imagey is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Imagey is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Imagey.  If not, see <http://www.gnu.org/licenses/>.
 */
package cloud.imagey.domain.token;

import static java.lang.System.currentTimeMillis;
import static java.util.Optional.empty;

import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import cloud.imagey.domain.mail.Email;
import cloud.imagey.domain.user.DeviceId;
import cloud.imagey.domain.user.DomainName;
import cloud.imagey.domain.user.User;

@ApplicationScoped
public class TokenService {

    public static final long ONE_HOUR = 60 * 60 * 1000;
    public static final long ONE_DAY = 24 * ONE_HOUR;
    public static final long ONE_WEEK = 7 * ONE_DAY;
    public static final long ONE_MONTH = 30 * ONE_DAY;

    /** Claim name carrying the {@link TokenType} of a token. */
    public static final String TYPE_CLAIM = "type";

    /**
     * Claim name (boolean) on an {@code AUTHENTICATION} token: {@code true} when the user asked to
     * stay signed in ("keep me logged in"). Such a session gets the month-long, persistent cookie
     * and is slid forward on activity; without the claim the session is treated as short-lived.
     */
    public static final String TRUSTED_CLAIM = "trusted";

    /**
     * Claim name (string) on an {@code AUTHENTICATION} token: the {@code DeviceId} whose challenge
     * was answered to obtain the session (ADR 0018). Missing on sessions from emailed links.
     */
    public static final String DEVICE_CLAIM = "device";

    /**
     * Claim name (number, epoch milliseconds) on an {@code AUTHENTICATION} token: when a device
     * challenge was last answered for this session (ADR 0024). Operations that must not rest on a
     * stolen session cookie alone, like scheduling the deletion of the account, demand a recent one.
     * The refresh filter carries it over unchanged.
     */
    public static final String AUTH_TIME_CLAIM = "authTime";

    /**
     * Claim name (string) on a guest {@code AUTHENTICATION} token (ADR 0013 A4): the home domain
     * (host, without scheme) of the user from another server. Guest tokens travel as bearer
     * tokens, never as cookies.
     */
    public static final String GUEST_CLAIM = "guest";

    /** {@code Max-Age} (seconds) of the persistent "keep me logged in" cookie. */
    public static final long TRUSTED_COOKIE_MAX_AGE_SECONDS = ONE_MONTH / 1000;

    /**
     * Attributes shared by every {@code token} cookie we set. {@code SameSite=Lax} - deliberately
     * not {@code Strict}: a {@code Strict} cookie is withheld by the browser on the top-level
     * navigation that launches the installed (standalone) PWA from the home screen, and on the
     * redirect that lands an emailed sign-in link, because neither is initiated from our own origin.
     * That threw the user back to the password prompt on every launch. {@code Lax} still keeps the
     * cookie off cross-site subrequests and cross-site {@code POST}s, which is the CSRF protection
     * that matters.
     */
    private static final String COOKIE_ATTRIBUTES = "; HttpOnly; SameSite=Lax; Path=/";

    private static final Logger LOG = LogManager.getLogger(TokenService.class);
    private static final String ISSUER = "https://imagey.cloud";

    /**
     * What a token is for. The pre-authentication tokens ({@code REGISTRATION}, {@code LOGIN},
     * {@code INVITATION}) travel in emailed links and carry the <em>email address</em> as subject,
     * because the account's {@link User#id() UserId} is not known yet (or not to the recipient).
     * The {@code AUTHENTICATION} token is the session cookie and carries the {@code UserId}.
     */
    public enum TokenType {
        REGISTRATION, LOGIN, INVITATION, AUTHENTICATION
    }

    @Inject
    @ConfigProperty(name = "authentication.secret")
    private String sharedSecret;

    /** Session cookie for an authenticated user; subject = {@link User#id()}. */
    public Token generateAuthenticationToken(User user, long validityInMilliseconds) {
        return generateAuthenticationToken(user, validityInMilliseconds, false);
    }

    /**
     * Session cookie for an authenticated user; subject = {@link User#id()}. When {@code trusted}
     * the token carries the {@link #TRUSTED_CLAIM} so an active session can be slid forward instead
     * of hard-expiring (see {@code AuthenticationTokenRefreshFilter}).
     */
    public Token generateAuthenticationToken(User user, long validityInMilliseconds, boolean trusted) {
        return generateAuthenticationToken(user, validityInMilliseconds, trusted, empty());
    }

    /**
     * Session cookie bound to {@code device} (if present): the session proves possession of that
     * device's private key (ADR 0018).
     */
    public Token generateAuthenticationToken(
        User user,
        long validityInMilliseconds,
        boolean trusted,
        Optional<DeviceId> device) {

        return generateAuthenticationToken(user, validityInMilliseconds, trusted, device, empty());
    }

    /** Like above, additionally carrying the time of the last answered challenge ({@link #AUTH_TIME_CLAIM}). */
    public Token generateAuthenticationToken(
        User user,
        long validityInMilliseconds,
        boolean trusted,
        Optional<DeviceId> device,
        Optional<Instant> authTime) {

        Map<String, Object> claims = new HashMap<>();
        claims.put(TRUSTED_CLAIM, trusted);
        device.ifPresent(d -> claims.put(DEVICE_CLAIM, d.id()));
        authTime.ifPresent(t -> claims.put(AUTH_TIME_CLAIM, t.toEpochMilli()));
        return generate(user.id().id(), TokenType.AUTHENTICATION, validityInMilliseconds, claims);
    }

    /**
     * Short-lived bearer token for a guest: a user of the server at {@code homeDomain}. Not
     * trusted, not bound to a device, and deliberately without a cookie variant.
     *
     * <p>The subject must be the <em>local</em> id of the guest (the {@code ForeignUserMapping} id
     * of F4), never an id the other server claims: the session is identified by the subject alone,
     * so a claimed id equal to a local user's would be that user. See docs/plans/federation.md, F4.
     *
     * <p>The lifetime comes from {@code FederationSettings.guestSessionTtl()} (15 minutes by
     * default, ADR 0013 decision 4).
     */
    public Token generateGuestToken(User user, DomainName homeDomain, long validityInMilliseconds) {
        String host = homeDomain.value().replaceFirst("^https?://", "");
        return generate(user.id().id(), TokenType.AUTHENTICATION, validityInMilliseconds,
            Map.of(TRUSTED_CLAIM, false, GUEST_CLAIM, host));
    }

    /**
     * The full {@code Set-Cookie} header value for an authenticated session. A {@code trusted}
     * ("keep me logged in") session lasts a month and is persistent ({@code Max-Age}); an untrusted
     * one lasts an hour and is dropped when the browser closes.
     */
    public String authenticationCookie(User user, boolean trusted) {
        return authenticationCookie(user, trusted, empty());
    }

    /** Like {@link #authenticationCookie(User, boolean)}, for a session bound to {@code device}. */
    public String authenticationCookie(User user, boolean trusted, Optional<DeviceId> device) {
        return authenticationCookie(user, trusted, device, empty());
    }

    /** Like above, for a session whose last answered challenge was at {@code authTime}. */
    public String authenticationCookie(
        User user, boolean trusted, Optional<DeviceId> device, Optional<Instant> authTime) {

        long validity = trusted ? ONE_MONTH : ONE_HOUR;
        Token token = generateAuthenticationToken(user, validity, trusted, device, authTime);
        String cookie = sessionAuthenticationCookie(token);
        if (trusted) {
            cookie += "; Max-Age=" + TRUSTED_COOKIE_MAX_AGE_SECONDS;
        }
        return cookie;
    }

    /**
     * Session cookie (no {@code Max-Age}, so the browser drops it when it closes) wrapping an
     * already-issued short-lived token - used by the emailed sign-in / registration / invitation
     * link filters, which mint their own one-hour {@code AUTHENTICATION} token.
     */
    public String sessionAuthenticationCookie(Token token) {
        return "token=" + token.token() + COOKIE_ATTRIBUTES;
    }

    /** Emailed link that finishes first-time registration; subject = email address. */
    public Token generateRegistrationToken(Email email, long validityInMilliseconds) {
        return generate(email.address(), TokenType.REGISTRATION, validityInMilliseconds);
    }

    /** Emailed link that signs an existing user in; subject = email address. */
    public Token generateLoginToken(Email email, long validityInMilliseconds) {
        return generate(email.address(), TokenType.LOGIN, validityInMilliseconds);
    }

    /** Emailed link that lets an invited, not-yet-registered address join; subject = email address. */
    public Token generateInvitationToken(Email email, long validityInMilliseconds) {
        return generate(email.address(), TokenType.INVITATION, validityInMilliseconds);
    }

    private Token generate(String subject, TokenType type, long validityInMilliseconds) {
        return generate(subject, type, validityInMilliseconds, Map.of());
    }

    private Token generate(String subject, TokenType type, long validityInMilliseconds, Map<String, Object> extraClaims) {
        LOG.info("Generate {} token with validity {}", type, validityInMilliseconds);
        try {
            JWSSigner signer = new MACSigner(Base64.getDecoder().decode(sharedSecret));
            JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder()
                .subject(subject)
                .issuer(ISSUER)
                .claim(TYPE_CLAIM, type.name())
                .expirationTime(new Date(System.currentTimeMillis() + validityInMilliseconds));
            extraClaims.forEach(claims::claim);
            JWTClaimsSet claimsSet = claims.build();
            SignedJWT signedJWT = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claimsSet);
            signedJWT.sign(signer);
            LOG.info("Token generated.");
            return new Token(signedJWT.serialize());
        } catch (JOSEException e) {
            LOG.error("Token could not be generated", e);
            throw new IllegalStateException(e);
        }
    }

    /** Whether {@code token} is a valid "keep me logged in" session (see {@link #TRUSTED_CLAIM}) of {@code user}. */
    public boolean isTrustedSessionOf(User user, Token token) {
        return decode(token)
            .filter(decoded -> decoded.isOfType(TokenType.AUTHENTICATION))
            .filter(decoded -> user.id().id().equals(decoded.jwt().getSubject()))
            .filter(DecodedToken::isTrusted)
            .isPresent();
    }

    public Optional<DecodedToken> decode(Token token) {
        try {
            SignedJWT signedJWT = SignedJWT.parse(token.token());
            JWSVerifier verifier = new MACVerifier(Base64.getDecoder().decode(sharedSecret));
            if (!signedJWT.verify(verifier)) {
                LOG.info("Signature invalid");
                return empty();
            }
            if (!ISSUER.equals(signedJWT.getJWTClaimsSet().getIssuer())) {
                LOG.info("Wrong issuer");
                return empty();
            }
            Date expirationTime = signedJWT.getJWTClaimsSet().getExpirationTime();
            if (!new Date().before(expirationTime)) {
                LOG.info("Token expired, current time: {}, expiration time: {}", currentTimeMillis(), expirationTime.getTime());
                return empty();
            }
            return Optional.of(new DecodedToken(signedJWT.getJWTClaimsSet()));
        } catch (Exception e) {
            LOG.warn("Token not valid", e);
            return empty();
        }
    }
}
