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
import static jakarta.ws.rs.core.Response.Status.ACCEPTED;
import static jakarta.ws.rs.core.Response.Status.NO_CONTENT;
import static jakarta.ws.rs.core.Response.Status.UNAUTHORIZED;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import jakarta.annotation.security.RolesAllowed;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.json.Json;
import jakarta.json.JsonObjectBuilder;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Response;

import cloud.imagey.application.authentication.SessionAuthTime;
import cloud.imagey.application.authentication.SessionDevice;
import cloud.imagey.domain.mail.Email;
import cloud.imagey.domain.user.AccountService;
import cloud.imagey.domain.user.AccountState;
import cloud.imagey.domain.user.DeviceService;
import cloud.imagey.domain.user.User;

/** Deleting an account with a grace period (ADR 0024). */
@Path("/")
@ApplicationScoped
public class AccountResource {

    /** How recent the answered challenge has to be for a deletion request. */
    static final Duration MAX_AUTH_AGE = Duration.ofMinutes(5);

    @Inject
    private AccountService accountService;
    @Inject
    private DeviceService deviceService;
    @Inject
    private HttpServletRequest request;
    @Inject
    private Clock clock;

    @POST
    @RolesAllowed("owner")
    @Path("{userId}/deletion")
    @Consumes(APPLICATION_JSON)
    @Produces(APPLICATION_JSON)
    public Response requestDeletion(@PathParam("userId") User user, DeletionRequest deletion) {
        // A cookie alone is not enough (ADR 0024): the session has to be bound to an activated device - any
        // session can register a new device and answer its challenge ...
        deviceService.requireActivatedDevice(user, SessionDevice.of(request));
        // ... whose challenge was answered a moment ago, which only a device that is unlocked can do.
        boolean fresh = SessionAuthTime.of(request)
            .filter(authTime -> Duration.between(authTime, clock.instant()).compareTo(MAX_AUTH_AGE) <= 0)
            .isPresent();
        if (!fresh) {
            return Response.status(UNAUTHORIZED).header("WWW-Authenticate", "reauthenticate").build();
        }
        Instant deleteAfter = accountService.scheduleDeletion(user, new Email(deletion.email()));
        return Response.status(ACCEPTED)
            .entity(Json.createObjectBuilder().add("deleteAfter", deleteAfter.toString()).build().toString())
            .build();
    }

    @DELETE
    @RolesAllowed("owner")
    @Path("{userId}/deletion")
    public Response cancelDeletion(@PathParam("userId") User user) {
        accountService.cancelDeletion(user);
        return Response.status(NO_CONTENT).build();
    }

    // Everyone signed in may ask: the clients of the counterparts of a chat, a group or a shared folder
    // need it to see whether the owner is leaving. It reveals nothing the server does not do anyway.
    @GET
    @RolesAllowed("authenticated")
    @Path("{userId}/status")
    @Produces(APPLICATION_JSON)
    public String status(@PathParam("userId") User user) {
        AccountState state = accountService.state(user);
        JsonObjectBuilder json = Json.createObjectBuilder().add("state", state.name());
        accountService.deleteAfter(user).ifPresent(deleteAfter -> json.add("deleteAfter", deleteAfter.toString()));
        return json.build().toString();
    }

    /** The e-mail address only serves the info mail and finding the index entry; it is never stored. */
    public record DeletionRequest(String email) {
    }
}
