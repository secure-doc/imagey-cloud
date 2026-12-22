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
import static jakarta.ws.rs.core.MediaType.MULTIPART_FORM_DATA;
import static jakarta.ws.rs.core.Response.Status.ACCEPTED;

import java.security.Principal;

import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ValidationException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;

import org.apache.cxf.jaxrs.ext.multipart.Multipart;

import cloud.imagey.application.authentication.SessionGuest;
import cloud.imagey.domain.encryption.EncryptedContent;
import cloud.imagey.domain.token.Kid;
import cloud.imagey.domain.user.RegistrationMetadata;
import cloud.imagey.domain.user.User;
import cloud.imagey.domain.user.UserRegistration;
import cloud.imagey.domain.user.UserRepository;
import cloud.imagey.domain.user.UserService;
import cloud.imagey.domain.user.VerificationRequest;
import cloud.imagey.infrastructure.ResourceForbiddenException;
import cloud.imagey.infrastructure.ResourceNotFoundException;

/**
 * The way to an account: <em>Registration</em> (see {@code CONTEXT.md}) and the mail that starts it or a login.
 *
 * <p>There are no passwords on the server. {@link #verifyUser} mails a link to the address, and whoever opens it
 * gets a session: {@code AuthenticationFilter} handles the link of a registered user, {@code RegistrationFilter}
 * and {@code InvitationFilter} those of a new one. The latter also create the id of the user. The new user's
 * client then generates all keys and uploads them with {@link #registerUser}; the server never sees a private
 * key unencrypted.
 *
 * <p>What a user does with a registered device is up to {@link ChallengeResource} and {@link DeviceResource}.
 */
@Path("/")
@ApplicationScoped
public class UserResource {

    @Inject
    private UserService userService;
    @Inject
    private UserRepository userRepository;
    @Inject
    private Provider<Principal> currentPrincipal;
    @Inject
    private ClientAddressProvider clientAddress;

    @POST
    @PermitAll
    @Consumes(MULTIPART_FORM_DATA)
    public Response registerUser(
        @Multipart("metadata") RegistrationMetadata metadata,
        @Multipart("settings") EncryptedContent settings,
        @Multipart("documentList") EncryptedContent documentList,
        @Multipart("chatList") EncryptedContent chatList,
        @Multipart("profile") EncryptedContent profile,
        @Context HttpServletRequest servlet) {

        // Their account is on their own server
        if (SessionGuest.of(servlet).isPresent()) {
            throw new ResourceForbiddenException("Registration refused: guests cannot register");
        }
        if (metadata == null) {
            throw new ValidationException("A registration needs metadata.");
        }
        if (!metadata.userId().id().equals(currentPrincipal.get().getName())) {
            throw new ResourceForbiddenException("Registration refused: the id belongs to another user");
        }

        userService.register(toRegistration(metadata, settings, documentList, chatList, profile));
        return Response.ok().build();
    }

    private static UserRegistration toRegistration(
        RegistrationMetadata metadata,
        EncryptedContent settings,
        EncryptedContent documentList,
        EncryptedContent chatList,
        EncryptedContent profile) {

        return new UserRegistration(
            metadata.deviceId(),
            metadata.userId(),
            metadata.encryptedPrivateKey(),
            metadata.mainPublicKey(),
            metadata.devicePublicKey(),
            metadata.deviceInfo(),
            settings,
            metadata.settingsKey(),
            metadata.documentList().id(),
            documentList,
            metadata.documentList().key(),
            metadata.chatList().id(),
            chatList,
            metadata.chatList().key(),
            metadata.profile().id(),
            profile,
            metadata.profile().key());
    }

    @GET
    @RolesAllowed("owner")
    @Path("{userId}/public-keys/{kid}")
    @Produces(APPLICATION_JSON)
    public String getKey(@PathParam("userId") User user, @PathParam("kid") Kid kid) {
        return userRepository.loadPublicKey(user, kid).orElseThrow(() -> new ResourceNotFoundException("Unknown public key"));
    }

    // Keyed by email, not userId: the caller is unauthenticated and does not know its own id yet.
    // The server resolves the address through UserMappingService and emails a login or registration
    // link accordingly. The answer does not tell which of the two: anybody could find out who has an account.
    // Only a server without self-registration answers 403 for an unknown address, the client has to tell the user.
    @POST
    @PermitAll
    @Path("verifications")
    @Consumes(APPLICATION_JSON)
    public Response verifyUser(VerificationRequest request, @Context HttpServletRequest servlet) {
        if (request == null) {
            throw new ValidationException("A verification needs an address.");
        }
        userService.startAuthenticationProcess(request.email(), clientAddress.clientOf(servlet));
        return Response.status(ACCEPTED).build();
    }
}
