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

import java.util.Optional;

import jakarta.annotation.security.RolesAllowed;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.json.Json;
import jakarta.json.JsonObject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;

import cloud.imagey.domain.federation.FederationAssertionService;
import cloud.imagey.domain.federation.FederationSettings;
import cloud.imagey.domain.federation.ForeignUserMappingService;
import cloud.imagey.domain.user.DomainName;
import cloud.imagey.domain.user.User;
import cloud.imagey.domain.user.UserId;

/**
 * The part of <em>Federation</em> (see {@code CONTEXT.md}, ADR 0013) that only the own, logged-in users may
 * call; what others may call is in {@link FederationResource}. It covers both directions:
 * <ul>
 *   <li>A user wants to go to another server: this server, their <em>Home Server</em>, signs an
 *       <em>Assertion</em> with which their client gets a <em>Guest Session</em> there.</li>
 *   <li>A user wants to share something with somebody on another server: this server gives that
 *       <em>Foreign Principal</em> an id, under which the key can be filed before they have ever been here.</li>
 * </ul>
 *
 * <p>The server knows addresses only as hashes. The client therefore has to send the address of its user,
 * and the server checks that it belongs to them.
 *
 * <p>The calls sit below {@code {userId}}, so that {@code owner} applies: a guest is never owner of these
 * paths and gets 403.
 */
@Path("/")
@ApplicationScoped
public class FederationUserResource {

    @Inject
    private FederationSettings settings;
    @Inject
    private FederationAssertionService assertionService;
    @Inject
    private ForeignUserMappingService foreignUserMappingService;
    @Inject
    private Provider<DomainName> currentDomain;

    /**
     * The assertion with which the user proves to the server {@code aud} that they own {@code email}
     * (F5). Every refusal is a 403 without details: it concerns the logged-in user alone, there is no
     * oracle to protect.
     */
    @POST
    @RolesAllowed("owner")
    @Path("{userId}/federation-assertions")
    @Consumes(APPLICATION_JSON)
    @Produces(APPLICATION_JSON)
    public JsonObject assertion(@PathParam("userId") User user, AssertionRequest request) {
        requireEnabled();
        AssertionRequest body = Optional.ofNullable(request).orElse(new AssertionRequest(null, null));
        String assertion = assertionService.vouchFor(user, body.email(), body.aud(), currentDomain.get());
        // Built by hand: Johnzon writes a record with a single component as the bare value
        return Json.createObjectBuilder().add("assertion", assertion).build();
    }

    /**
     * The id {@code address} at {@code domain} has on this server (A6), created if it has none yet. Not
     * rate limited on purpose: only logged-in local users can call it, and a mapping is a tiny object.
     */
    @POST
    @RolesAllowed("owner")
    @Path("{userId}/foreign-principals")
    @Consumes(APPLICATION_JSON)
    @Produces(APPLICATION_JSON)
    public JsonObject foreignPrincipal(@PathParam("userId") User user, ForeignPrincipalRequest request) {
        requireEnabled();
        ForeignPrincipalRequest body = Optional.ofNullable(request).orElse(new ForeignPrincipalRequest(null, null));
        UserId id = foreignUserMappingService.registerPrincipal(body.domain(), body.address());
        return Json.createObjectBuilder().add("userId", id.id()).build();
    }

    private void requireEnabled() {
        if (!settings.enabled()) {
            throw new NotFoundException();
        }
    }

    public record AssertionRequest(String aud, String email) {
    }

    public record ForeignPrincipalRequest(String domain, String address) {
    }
}
