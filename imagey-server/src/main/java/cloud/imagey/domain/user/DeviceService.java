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
package cloud.imagey.domain.user;

import java.util.Optional;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import cloud.imagey.domain.encryption.PrivateKeyMetadata;
import cloud.imagey.domain.encryption.PublicKey;
import cloud.imagey.domain.push.PushSubscription;
import cloud.imagey.infrastructure.ResourceForbiddenException;
import cloud.imagey.infrastructure.ResourceNotFoundException;

/**
 * Decides who may write what belongs to a device (ADR 0018). {@code sessionDevice} is always the device
 * the session is bound to; it is empty for a session that comes from an emailed link.
 *
 * <p>The reason of a refusal is logged where the exception is mapped to a response, so it names a device
 * only after it turned out to be registered, and never the user.
 */
@ApplicationScoped
public class DeviceService {

    private static final Logger LOG = LogManager.getLogger(DeviceService.class);

    @Inject
    private DeviceRepository deviceRepository;

    /** Any session of the user may register a device, but not replace the key of a registered one. */
    public void registerDevice(User user, DeviceId deviceId, PublicKey key) {
        deviceRepository.storeDevicePublicKey(user, deviceId, key);
        LOG.debug("Device {} is registered", deviceId.id());
    }

    /**
     * Needs a session bound to an activated device - or the info is the first one of a device that is not
     * activated yet: the one write of a freshly registered device, made on the email session. The device
     * has to be registered, otherwise any id would show up as a device.
     */
    public void storeInfo(User user, DeviceId deviceId, EncryptedDeviceInfo info, Optional<DeviceId> sessionDevice) {
        requireRegistered(user, deviceId);
        if (!isActivated(user, sessionDevice) && !isFirstInfoOfPendingDevice(user, deviceId)) {
            throw new ResourceForbiddenException(
                "Info of device " + deviceId.id() + " refused: session is not bound to an activated device");
        }
        deviceRepository.storeDeviceInfo(user, deviceId, info);
        LOG.debug("Stored info of device {}", deviceId.id());
    }

    /** Only an activated device may hand the main key to another one, and only in its own name. */
    public void activate(User user, DeviceId deviceId, PrivateKeyMetadata key, Optional<DeviceId> sessionDevice) {
        requireRegistered(user, deviceId);
        if (!isActivated(user, sessionDevice.filter(device -> device.equals(key.encryptingDeviceId())))) {
            throw new ResourceForbiddenException(
                "Activation of device " + deviceId.id() + " refused: session is not bound to the activated encrypting device");
        }
        deviceRepository.storeEncryptedPrivateKey(user, deviceId, key);
        LOG.debug("Activated device {}", deviceId.id());
    }

    /** The recovery key only matters to the device it belongs to. */
    public void storeRecoveryKey(User user, DeviceId deviceId, String recoveryKey, Optional<DeviceId> sessionDevice) {
        requireBoundToThisDevice(user, deviceId, sessionDevice);
        deviceRepository.storeDeviceRecoveryKey(user, deviceId, recoveryKey);
        LOG.debug("Stored recovery key of device {}", deviceId.id());
    }

    /** The subscription only matters to the device it belongs to (ADR 0020). */
    public void storePushSubscription(
        User user, DeviceId deviceId, PushSubscription subscription, Optional<DeviceId> sessionDevice) {

        requireBoundToThisDevice(user, deviceId, sessionDevice);
        deviceRepository.storePushSubscription(user, deviceId, subscription);
        LOG.debug("Stored push subscription of device {}", deviceId.id());
    }

    public void deletePushSubscription(User user, DeviceId deviceId, Optional<DeviceId> sessionDevice) {
        requireBoundToThisDevice(user, deviceId, sessionDevice);
        deviceRepository.deletePushSubscription(user, deviceId);
        LOG.debug("Deleted push subscription of device {}", deviceId.id());
    }

    /** For what concerns the whole account: a device that only registered itself has proven nothing. */
    public void requireActivatedDevice(User user, Optional<DeviceId> sessionDevice) {
        if (!isActivated(user, sessionDevice)) {
            throw new ResourceForbiddenException("Request refused: session is not bound to an activated device");
        }
    }

    private void requireRegistered(User user, DeviceId deviceId) {
        if (!deviceRepository.isRegistered(user, deviceId)) {
            throw new ResourceNotFoundException("Write refused: unknown device");
        }
    }

    private void requireBoundToThisDevice(User user, DeviceId deviceId, Optional<DeviceId> sessionDevice) {
        requireRegistered(user, deviceId);
        if (sessionDevice.filter(deviceId::equals).isEmpty()) {
            throw new ResourceForbiddenException(
                "Write to device " + deviceId.id() + " refused: session is not bound to this device");
        }
    }

    private boolean isActivated(User user, Optional<DeviceId> device) {
        return device.filter(id -> deviceRepository.isActivated(user, id)).isPresent();
    }

    private boolean isFirstInfoOfPendingDevice(User user, DeviceId deviceId) {
        return !deviceRepository.isActivated(user, deviceId)
            && deviceRepository.loadDeviceInfo(user, deviceId).isEmpty();
    }
}
