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

import java.io.IOException;
import java.io.StringReader;
import java.util.List;
import java.util.Optional;

import jakarta.annotation.security.RolesAllowed;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.json.Json;
import jakarta.json.JsonException;
import jakarta.json.JsonReader;
import jakarta.json.JsonString;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Response;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import cloud.imagey.application.authentication.SessionDevice;
import cloud.imagey.domain.encryption.PrivateKeyMetadata;
import cloud.imagey.domain.encryption.PublicKey;
import cloud.imagey.domain.push.PushSubscription;
import cloud.imagey.domain.token.Kid;
import cloud.imagey.domain.user.Device;
import cloud.imagey.domain.user.DeviceId;
import cloud.imagey.domain.user.DeviceRepository;
import cloud.imagey.domain.user.DeviceService;
import cloud.imagey.domain.user.EncryptedDeviceInfo;
import cloud.imagey.domain.user.User;

/**
 * Manages the <em>Devices</em> of a user (see {@code CONTEXT.md}): registering a device, activating it by
 * handing it the private main key, and storing what belongs to it (encrypted info, recovery key, push
 * subscription). Private keys and the info arrive encrypted, so the server cannot read them. The recovery
 * key does not, but it is of no use without the encrypted private key that only the device itself holds.
 *
 * <p>All endpoints require the {@code owner} role, but an emailed link is enough to get that one. Writes
 * that could damage existing devices therefore also require a session bound to a device (ADR 0018), which
 * only {@link ChallengeResource} issues. {@link DeviceService} decides who may write what.
 */
@ApplicationScoped
@Path("{userId}/devices")
public class DeviceResource {

    private static final Logger LOG = LogManager.getLogger(DeviceResource.class);

    @Inject
    private DeviceRepository deviceRepository;
    @Inject
    private DeviceService deviceService;
    @Inject
    private HttpServletRequest request;
    @Inject
    @ConfigProperty(name = "push.allowed-hosts")
    private List<String> allowedPushHosts;

    @GET
    @RolesAllowed("owner")
    @Produces(APPLICATION_JSON)
    public List<Device> getDevices(@PathParam("userId") User user) {
        return deviceRepository.loadDevices(user);
    }

    /** The info is opaque ciphertext to us (ADR 0017), sent as a JSON string. */
    @PUT
    @RolesAllowed("owner")
    @Path("{deviceId}/info")
    @Consumes(APPLICATION_JSON)
    public Response storeDeviceInfo(
        @PathParam("userId") User user,
        @PathParam("deviceId") DeviceId deviceId,
        String info) {

        deviceService.storeInfo(user, deviceId, parseDeviceInfo(info), sessionDevice());
        return Response.ok().build();
    }

    private Optional<DeviceId> sessionDevice() {
        return SessionDevice.of(request);
    }

    private static EncryptedDeviceInfo parseDeviceInfo(String json) {
        try (JsonReader reader = Json.createReader(new StringReader(json))) {
            if (reader.readValue() instanceof JsonString info) {
                return new EncryptedDeviceInfo(info.getString());
            }
        } catch (JsonException | IllegalArgumentException e) {
            // Without the exception: its message may contain the unchecked input
            LOG.debug("Device info is malformed");
        }
        LOG.info("Device info refused: not a base64 JSON string");
        throw new BadRequestException("Device info must be a base64 JSON string");
    }

    @POST
    @RolesAllowed("owner")
    @Path("{deviceId}/public-keys")
    @Consumes(APPLICATION_JSON)
    public Response storeDevicePublicKey(
        @PathParam("userId") User user,
        @PathParam("deviceId") DeviceId deviceId,
        String key) throws IOException {

        deviceService.registerDevice(user, deviceId, new PublicKey(key));
        return Response.ok().build();
    }

    @GET
    @RolesAllowed("owner")
    @Path("{deviceId}/public-keys/{kid}")
    @Produces(APPLICATION_JSON)
    public PublicKey getDevicePublicKey(
        @PathParam("userId") User user,
        @PathParam("deviceId") DeviceId deviceId,
        @PathParam("kid") Kid kid) throws IOException {

        return deviceRepository.loadDevicePublicKey(user, deviceId, kid).orElseThrow(NotFoundException::new);
    }

    @POST
    @RolesAllowed("owner")
    @Path("{deviceId}/private-keys")
    @Consumes(APPLICATION_JSON)
    public Response storeEncryptedPrivateKey(
        @PathParam("userId") User user,
        @PathParam("deviceId") DeviceId deviceId,
        PrivateKeyMetadata key) throws IOException {

        deviceService.activate(user, deviceId, key, sessionDevice());
        return Response.ok().build();
    }

    @GET
    @RolesAllowed("owner")
    @Path("{deviceId}/private-keys/{kid}")
    @Produces(APPLICATION_JSON)
    public PrivateKeyMetadata getEncryptedPrivateKey(
        @PathParam("userId") User user,
        @PathParam("deviceId") DeviceId deviceId,
        @PathParam("kid") Kid kid) throws IOException {

        return deviceRepository.loadPrivateKey(user, deviceId, kid).orElseThrow(() -> new NotFoundException());
    }

    @POST
    @RolesAllowed("owner")
    @Path("{deviceId}/recovery-key")
    @Consumes(APPLICATION_JSON)
    public Response storeDeviceRecoveryKey(
        @PathParam("userId") User user,
        @PathParam("deviceId") DeviceId deviceId,
        String recoveryKey) throws IOException {

        deviceService.storeRecoveryKey(user, deviceId, recoveryKey, sessionDevice());
        return Response.ok().build();
    }

    @GET
    @RolesAllowed("owner")
    @Path("{deviceId}/recovery-key")
    @Produces(APPLICATION_JSON)
    public String getDeviceRecoveryKey(
        @PathParam("userId") User user,
        @PathParam("deviceId") DeviceId deviceId) throws IOException {

        return deviceRepository.loadDeviceRecoveryKey(user, deviceId).orElseThrow(NotFoundException::new);
    }

    @PUT
    @RolesAllowed("owner")
    @Path("{deviceId}/push-subscription")
    @Consumes(APPLICATION_JSON)
    public Response storePushSubscription(
        @PathParam("userId") User user,
        @PathParam("deviceId") DeviceId deviceId,
        PushSubscriptionRequest subscription) {

        PushSubscription validated = PushSubscription.parse(
            subscription.endpoint(), subscription.p256dh(), subscription.auth(), allowedPushHosts);
        deviceService.storePushSubscription(user, deviceId, validated, sessionDevice());
        return Response.noContent().build();
    }

    @DELETE
    @RolesAllowed("owner")
    @Path("{deviceId}/push-subscription")
    public Response deletePushSubscription(
        @PathParam("userId") User user,
        @PathParam("deviceId") DeviceId deviceId) {

        deviceService.deletePushSubscription(user, deviceId, sessionDevice());
        return Response.noContent().build();
    }

    /** The wire shape of a PUT body; validated and turned into a {@link PushSubscription} by the caller. */
    public record PushSubscriptionRequest(String endpoint, String p256dh, String auth) {
    }
}
