import { Email, JsonWebKeyPairs } from "../contexts/AuthenticationContext";
import { deviceService } from "../device/DeviceService";
import { deviceRepository } from "../device/DeviceRepository";
import { authenticationRepository } from "./AuthenticationRepository";
import { cryptoService } from "./CryptoService";

import { ResponseError } from "./ResponseError";
import { contactService } from "../contact/ContactService";
import { contactRepository } from "../contact/ContactRepository";
import { DeviceId, Nonce, Password, UserId } from "./UserId";
import { documentService } from "../document/DocumentService";
import { Profile } from "../profile/Profile";
import { publicProfileService } from "../profile/publicProfileService";

export type { Nonce };
export type EncryptedRecoveryKey = string;

export enum RegistrationResult {
  // A login or a registration link; the server does not tell which.
  MailSent,
  TooManyRequests,
  ServiceUnavailable,
  // 403: this server creates no account for an unknown address (registration.mode
  // invite or closed); the client cannot tell which of the two.
  RegistrationClosed,
  Error,
}

export const authenticationService = {
  register: async (
    userId: UserId,
    email: Email,
    password: Password,
    inviter?: UserId,
    // Only asked for (and only meaningful) on an invite-based registration -
    // see RegistrationDialog.tsx and docs/plans/chat-public-profile.md §3.6.
    displayName?: string,
  ): Promise<JsonWebKeyPairs> => {
    // The three roots have no data dependency on each other - run them in
    // parallel (each is a WebCrypto round-trip).
    const [device, mainKeyPair, settingsKey] = await Promise.all([
      deviceService.initializeDevice(userId, password),
      cryptoService.initializeKeyPair(),
      cryptoService.generateSymmetricKey(),
    ]);

    const documentListId = cryptoService.generateUuid();
    const chatListId = cryptoService.generateUuid();
    const profileId = cryptoService.generateUuid();

    // Each bootstrap document (document list, chat list, profile) gets its own
    // symmetric key, wrapped under the settings key, plus its encrypted body.
    // The three are independent of each other, as are the settings blobs below.
    const encryptBootstrapDocument = async (plaintext: string) => {
      const key = await cryptoService.generateSymmetricKey();
      const [wrappedKey, encryptedDocument] = await Promise.all([
        cryptoService.encryptKey(key, settingsKey),
        cryptoService
          .encryptDocument(key, [new TextEncoder().encode(plaintext).buffer])
          .then((blobs) => blobs[0]),
      ]);
      return { wrappedKey, encryptedDocument };
    };

    const [
      encryptedPrivateMainKey,
      encryptedDeviceInfo,
      encryptedSettingsKey,
      encryptedSettings,
      documentList,
      chatList,
      profile,
    ] = await Promise.all([
      cryptoService.encryptKey(
        mainKeyPair.privateKey,
        device.deviceKeyPair.publicKey,
        device.deviceKeyPair.privateKey,
      ),
      deviceService.encryptDeviceInfo(
        device.info,
        mainKeyPair.privateKey,
        device.deviceKeyPair.publicKey,
        userId,
        device.deviceId,
      ),
      cryptoService.encryptKey(
        settingsKey,
        mainKeyPair.publicKey,
        mainKeyPair.privateKey,
      ),
      cryptoService
        .encryptDocument(settingsKey, [
          new TextEncoder().encode(`
			{
				"documents": "${documentListId}",
				"chats": "${chatListId}",
				"profile": "${profileId}"
			}
		  `).buffer,
        ])
        .then((blobs) => blobs[0]),
      encryptBootstrapDocument(
        `{"documents": [], "type": "folder", "name": "Documents"}`,
      ),
      encryptBootstrapDocument(
        `{"contacts": [], "type": "chatList", "name": "Chats"}`,
      ),
      encryptBootstrapDocument(`{"emails": ["${email}"], "type": "profile"}`),
    ]);

    await authenticationRepository.register(
      {
        userId,
        deviceId: device.deviceId,
        devicePublicKey: device.deviceKeyPair.publicKey,
        mainPublicKey: mainKeyPair.publicKey,
        encryptedPrivateKey: encryptedPrivateMainKey,
        deviceInfo: encryptedDeviceInfo,
        settingsKey: {
          issuer: userId,
          kid: "0",
          sharedKey: encryptedSettingsKey,
        },
        documentList: {
          id: documentListId,
          key: {
            issuer: userId,
            kid: userId,
            sharedKey: documentList.wrappedKey,
          },
        },
        chatList: {
          id: chatListId,
          key: {
            issuer: userId,
            kid: userId,
            sharedKey: chatList.wrappedKey,
          },
        },
        profile: {
          id: profileId,
          key: {
            issuer: userId,
            kid: userId,
            sharedKey: profile.wrappedKey,
          },
        },
      },
      {
        settings: encryptedSettings,
        documentList: documentList.encryptedDocument,
        chatList: chatList.encryptedDocument,
        profile: profile.encryptedDocument,
      },
    );
    if (inviter) {
      // The inviter's public main key travels with the invitation itself: it
      // is on our own contact-request entry (the server persisted it there
      // when the invite was sent). No public-key fetch, no key in the link.
      const invitation = (
        await contactRepository.getContactRequests(userId)
      ).find(
        (request) =>
          request.inviter === inviter && request.status === "INVITED",
      );
      if (!invitation) {
        throw new Error("No pending invitation from " + inviter + " to accept");
      }
      const settings = await documentService.getSettings(
        userId,
        mainKeyPair.publicKey,
        mainKeyPair.privateKey,
      );
      // §3.6: ensure our own public profile exists - named with the display name collected in the
      // password dialog for this invite-registration flow - before accepting, so the chat metadata
      // acceptContactRequest writes always has a named public-profile to point at for us.
      const profile = (await documentService.loadDocument(
        userId,
        settings.profile,
        userId,
        settings.settingsKey,
      )) as Profile;
      const { publicProfile } = displayName
        ? await publicProfileService.updateName(
            userId,
            settings.profile,
            profile,
            displayName,
          )
        : await publicProfileService.ensurePublicProfile(
            userId,
            settings.profile,
            profile,
          );
      await contactService.acceptContactRequest(
        userId,
        invitation,
        email,
        publicProfile,
        settings,
        mainKeyPair,
      );
    }
    return {
      mainKeyPair,
      deviceKeyPair: device.deviceKeyPair,
    };
  },
  startAuthentication: async (email: Email): Promise<RegistrationResult> => {
    try {
      await authenticationRepository.startAuthentication(email);
      return RegistrationResult.MailSent;
    } catch (e) {
      if (e === ResponseError.TOO_MANY_REQUESTS) {
        return Promise.resolve(RegistrationResult.TooManyRequests);
      }
      if (e === ResponseError.SERVICE_UNAVAILABLE) {
        return Promise.resolve(RegistrationResult.ServiceUnavailable);
      }
      if (e === ResponseError.FORBIDDEN) {
        return Promise.resolve(RegistrationResult.RegistrationClosed);
      }
      return Promise.resolve(RegistrationResult.Error);
    }
  },
  requestChallenge: async (
    userId: UserId,
    deviceId: DeviceId,
  ): Promise<{ nonce: Nonce; ephemeralPublicKey: JsonWebKey }> => {
    try {
      return await authenticationRepository.requestChallenge(userId, deviceId);
    } catch {
      return Promise.reject("Failed to request challenge");
    }
  },
  // Proves possession of the device key and swaps the session cookie for one
  // bound to that device (ADR 0018).
  answerChallenge: async (
    userId: UserId,
    deviceId: DeviceId,
    privateDeviceKey: JsonWebKey,
    trustedDevice: boolean | "keep",
    challenge?: { nonce: Nonce; ephemeralPublicKey: JsonWebKey },
  ): Promise<void> => {
    const { nonce, ephemeralPublicKey } =
      challenge ??
      (await authenticationService.requestChallenge(userId, deviceId));
    const signature = await cryptoService.encryptChallengeNonce(
      nonce,
      ephemeralPublicKey,
      privateDeviceKey,
    );
    try {
      await authenticationRepository.authenticateWithChallenge(
        userId,
        deviceId,
        signature,
        trustedDevice,
      );
    } catch {
      return Promise.reject("Authentication failed");
    }
  },
  // Binds the current session to this device without the password (the private
  // device key is in memory after unlock). The server keeps the trusted state
  // of the session being replaced (neither downgrading a trusted session nor
  // upgrading an email-link one) and - unlike a sign-in - the recovery key is
  // not rotated.
  bindSession: async (
    userId: UserId,
    privateDeviceKey: JsonWebKey,
  ): Promise<void> => {
    const deviceId = deviceRepository.loadDeviceId(userId);
    if (!deviceId) {
      return Promise.reject("deviceId not found");
    }
    await authenticationService.answerChallenge(
      userId,
      deviceId,
      privateDeviceKey,
      "keep",
    );
  },
  // Runs a write that needs a device-bound session (ADR 0018). If the server
  // rejects it with 403 the session is bound to this device and the write is
  // retried once; any other error, or a second 403, is passed on.
  withBoundSession: async <T>(
    userId: UserId,
    privateDeviceKey: JsonWebKey,
    write: () => Promise<T>,
  ): Promise<T> => {
    try {
      return await write();
    } catch (e) {
      if (e !== ResponseError.FORBIDDEN) {
        throw e;
      }
    }
    await authenticationService.bindSession(userId, privateDeviceKey);
    return write();
  },
  // Schedules the deletion of the account (ADR 0024). The server cannot check
  // the password, so the client does: only the right password unlocks the
  // device key, and only that key answers the fresh challenge the server
  // demands (at most 5 minutes old). Does not rotate the recovery key.
  deleteAccount: async (
    userId: UserId,
    email: Email,
    password: Password,
  ): Promise<{ deleteAfter: string }> => {
    const deviceId = deviceRepository.loadDeviceId(userId);
    if (!deviceId) {
      return Promise.reject("deviceId not found");
    }
    const privateDeviceKey = await deviceService.unlockLocalDeviceKey(
      deviceId,
      password,
    );
    await authenticationService.answerChallenge(
      userId,
      deviceId,
      privateDeviceKey,
      "keep",
    );
    return authenticationRepository.requestAccountDeletion(userId, email);
  },
  authenticateWithChallenge: async (
    userId: UserId,
    deviceId: DeviceId,
    password: Password,
    trustedDevice: boolean = false,
  ): Promise<{ privateMainKey: JsonWebKey; privateDeviceKey: JsonWebKey }> => {
    const challenge = await authenticationService.requestChallenge(
      userId,
      deviceId,
    );
    const privateDeviceKey = await deviceService.unlockLocalDeviceKey(
      deviceId,
      password,
    );
    await authenticationService.answerChallenge(
      userId,
      deviceId,
      privateDeviceKey,
      trustedDevice,
      challenge,
    );

    if (trustedDevice) {
      const recoveryKeyArray = new Uint8Array(32);
      crypto.getRandomValues(recoveryKeyArray);
      const recoveryKey = Array.from(recoveryKeyArray)
        .map((b) => b.toString(16).padStart(2, "0"))
        .join("");

      const encryptedRecoveryDeviceKey =
        await cryptoService.encryptPrivatePasswordKey(
          privateDeviceKey,
          recoveryKey,
        );

      try {
        // Persist the new key on the server FIRST, then the matching local blob:
        // the two must stay in lock-step for auto-login to work. If the server
        // write fails we keep the previous (still consistent) local blob rather
        // than leaving a local blob the server can no longer decrypt.
        await authenticationRepository.storeRecoveryKey(
          userId,
          deviceId,
          recoveryKey,
        );
        deviceRepository.storeRecoveryKey(deviceId, encryptedRecoveryDeviceKey);
      } catch {
        console.warn("Failed to store recovery key on server");
      }
    }

    const privateMainKey = await authenticationService.loadPrivateMainKey(
      userId,
      deviceId,
      privateDeviceKey,
    );

    return { privateMainKey, privateDeviceKey };
  },
  loadPrivateMainKey: async (
    userId: UserId,
    deviceId: DeviceId,
    privateDeviceKey: JsonWebKey,
  ): Promise<JsonWebKey> => {
    const encryptedPrivateMainKey =
      await authenticationRepository.loadPrivateMainKey(userId, deviceId);
    const publicDeviceKey = await authenticationRepository.loadPublicDeviceKey(
      userId,
      encryptedPrivateMainKey.encryptingDeviceId,
    );
    const decryptedPrivateMainKey = await cryptoService.decryptKey(
      encryptedPrivateMainKey.key,
      publicDeviceKey,
      privateDeviceKey,
    );
    return decryptedPrivateMainKey;
  },
  autoLogin: async (
    userId: UserId,
    deviceId: DeviceId,
    encryptedRecoveryDeviceKey: EncryptedRecoveryKey,
  ): Promise<{
    privateMainKey: JsonWebKey;
    privateDeviceKey: JsonWebKey;
    publicDeviceKey: JsonWebKey;
  }> => {
    const recoveryKey = await authenticationRepository.loadRecoveryKey(
      userId,
      deviceId,
    );
    const privateDeviceKey = await cryptoService.decryptPrivatePasswordKey(
      encryptedRecoveryDeviceKey,
      recoveryKey,
    );
    const privateMainKey = await authenticationService.loadPrivateMainKey(
      userId,
      deviceId,
      privateDeviceKey,
    );
    const publicDeviceKey = await authenticationRepository.loadPublicDeviceKey(
      userId,
      deviceId,
    );

    return { privateMainKey, privateDeviceKey, publicDeviceKey };
  },
};
