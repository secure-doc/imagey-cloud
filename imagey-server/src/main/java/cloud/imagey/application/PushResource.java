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

import static jakarta.ws.rs.core.MediaType.TEXT_PLAIN;

import jakarta.annotation.security.PermitAll;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;

import cloud.imagey.infrastructure.push.VapidKeys;

/**
 * Publishes the public one of the <em>VAPID Keys</em> (see {@code CONTEXT.md}). A browser needs it to create a
 * <em>Push Subscription</em> that only this server can use. It is the same for everybody and no secret, so no
 * session is needed.
 *
 * <p>The subscription itself belongs to a device and is stored by {@link DeviceResource}. What is sent to it,
 * and when, is decided by {@code PushNotificationService} (ADR 0020).
 */
@ApplicationScoped
@Path("push")
public class PushResource {

    @Inject
    private VapidKeys vapidKeys;

    /**
     * 404 if push is off because no VAPID keys are configured. The client does not ask in advance: a user
     * who turns notifications on gets an error then.
     */
    @GET
    @Path("vapid-public-key")
    @PermitAll
    @Produces(TEXT_PLAIN)
    public String vapidPublicKey() {
        if (!vapidKeys.isEnabled()) {
            throw new NotFoundException();
        }
        return vapidKeys.publicKeyBase64Url();
    }
}
