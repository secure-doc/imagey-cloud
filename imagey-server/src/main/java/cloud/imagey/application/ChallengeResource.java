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
package cloud.imagey.application;

import static jakarta.ws.rs.core.MediaType.APPLICATION_JSON;
import static java.util.Optional.ofNullable;

import java.time.Instant;
import java.util.Optional;
import java.util.function.Predicate;

import jakarta.annotation.security.PermitAll;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.CookieParam;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.Response;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import cloud.imagey.domain.authentication.ChallengeService;
import cloud.imagey.domain.authentication.ChallengeService.ChallengeResponse;
import cloud.imagey.domain.authentication.ChallengeSignature;
import cloud.imagey.domain.token.Token;
import cloud.imagey.domain.token.TokenService;
import cloud.imagey.domain.user.DeviceId;
import cloud.imagey.domain.user.User;

/**
 * Lets a registered device sign in by answering a <em>Challenge</em> (see {@code CONTEXT.md}), without
 * an emailed link. An emailed link only proves access to the mailbox, whereas an answered challenge
 * proves possession of the private device key. This is therefore the only place that issues a session
 * bound to a device, which changes to the user's devices require (ADR 0018).
 *
 * <p>The user's password never reaches the server: it only unlocks the private device key on the client.
 *
 * <p>Both endpoints are {@code @PermitAll}, because the caller usually has no valid session yet.
 */
@Path("{userId}/devices")
@ApplicationScoped
public class ChallengeResource {

    private static final Logger LOG = LogManager.getLogger(ChallengeResource.class);

    @Inject
    private ChallengeService challengeService;
    @Inject
    private TokenService tokenService;

    @POST
    @PermitAll
    @Path("{deviceId}/challenges")
    @Produces(APPLICATION_JSON)
    public Response createChallenge(@PathParam("userId") User user, @PathParam("deviceId") DeviceId deviceId) {
        ChallengeResponse challenge = challengeService.createChallenge(user, deviceId);
        return Response.status(Response.Status.CREATED).entity(challenge).build();
    }

    @POST
    @PermitAll
    @Path("{deviceId}/authentications")
    @Consumes(APPLICATION_JSON)
    public Response verifyChallenge(
        @PathParam("userId") User user,
        @PathParam("deviceId") DeviceId deviceId,
        @QueryParam("trusted") @DefaultValue("false") boolean trusted,
        @QueryParam("rebind") @DefaultValue("false") boolean rebinding,
        @CookieParam("token") Cookie session,
        ChallengeSignature signature) {

        challengeService.verifyChallenge(user, deviceId, signature);

        // Re-binding an existing session (ADR 0018) must not change whether it is trusted.
        boolean trustedSession = ofNullable(session)
            .filter(onlyWhen(rebinding))
            .map(Cookie::getValue)
            .map(Token::new)
            .map(token -> tokenService.isTrustedSessionOf(user, token))
            .orElse(isTrustedSignIn(trusted, rebinding));
        LOG.debug("Session issued for device {} (trusted: {}, rebind: {})", deviceId.id(), trustedSession, rebinding);
        return Response.ok()
                .header("Set-Cookie", tokenService.authenticationCookie(
                    user, trustedSession, Optional.of(deviceId), Optional.of(Instant.now())))
                .build();
    }

    /** Re-binding without a current session is no sign-in, so it must not lead to a trusted session. */
    private static boolean isTrustedSignIn(boolean trusted, boolean rebinding) {
        return trusted && !rebinding;
    }

    private static <T> Predicate<T> onlyWhen(boolean condition) {
        return p -> condition;
    }
}
