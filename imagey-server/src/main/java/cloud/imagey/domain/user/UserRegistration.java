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

import jakarta.validation.ValidationException;

import cloud.imagey.domain.document.DocumentId;
import cloud.imagey.domain.encryption.EncryptedContent;
import cloud.imagey.domain.encryption.EncryptedPrivateKey;
import cloud.imagey.domain.encryption.EncryptedSharedKey;
import cloud.imagey.domain.encryption.PublicKey;

// Registration bootstraps four documents at once - settings, documentList, chatList and profile -
// each with its own id (settings always uses the user's own userId, see UserService.register), a
// self-key (EncryptedSharedKey, whose kid is chosen by the client - see
// AuthenticationService.ts/AuthenticationRepository.ts) and its encrypted content.
public record UserRegistration(
    DeviceId deviceId,
    UserId userId,
    EncryptedPrivateKey encryptedPrivateKey,
    PublicKey mainPublicKey,
    PublicKey devicePublicKey,
    EncryptedDeviceInfo deviceInfo,
    EncryptedContent settings,
    EncryptedSharedKey settingsSharedKey,
    DocumentId documentListId,
    EncryptedContent documentList,
    EncryptedSharedKey documentListSharedKey,
    DocumentId chatListId,
    EncryptedContent chatList,
    EncryptedSharedKey chatListSharedKey,
    DocumentId profileId,
    EncryptedContent profile,
    EncryptedSharedKey profileSharedKey) {

    // The rest is checked by RegistrationMetadata
    public UserRegistration {
        if (settings == null || documentList == null || chatList == null || profile == null) {
            throw new ValidationException("A registration needs the contents of all four documents.");
        }
    }
}
