import { ResponseError } from "./ResponseError";
import { EncryptedDevice } from "../device/DeviceInfo";

export interface SharedKey {
  issuer: string;
  kid: string;
  sharedKey: string;
}

// The scalar half of a registration request - serialized as the single JSON "metadata" multipart
// part. Keys must match the server-side RegistrationMetadata record component names character for
// character (see cloud.imagey.domain.user.RegistrationMetadata / AbstractRecordConverter). The
// userId is the one the server minted and handed back on the `?userId=` redirect.
export interface RegistrationMetadata {
  userId: string;
  deviceId: string;
  devicePublicKey: JsonWebKey;
  mainPublicKey: JsonWebKey;
  encryptedPrivateKey: string;
  // The registering device's DeviceInfo, encrypted (ADR 0017).
  deviceInfo: string;
  settingsKey: SharedKey;
  documentList: { id: string; key: SharedKey };
  chatList: { id: string; key: SharedKey };
  profile: { id: string; key: SharedKey };
}

// The four opaque encrypted document blobs, sent as their own binary parts alongside "metadata".
export interface RegistrationContents {
  settings: ArrayBuffer;
  documentList: ArrayBuffer;
  chatList: ArrayBuffer;
  profile: ArrayBuffer;
}

export type AccountState = "ACTIVE" | "DELETION_SCHEDULED";

export const authenticationRepository = {
  register: async (
    metadata: RegistrationMetadata,
    contents: RegistrationContents,
  ) => {
    const formData = new FormData();
    formData.append(
      "metadata",
      // The content type is mandatory - a plain Blob defaults to application/octet-stream, which
      // CXF routes to the wrong MessageBodyReader and registration fails.
      new Blob([JSON.stringify(metadata)], { type: "application/json" }),
    );
    formData.append(
      "settings",
      new Blob([contents.settings], { type: "application/octet-stream" }),
    );
    formData.append(
      "documentList",
      new Blob([contents.documentList], { type: "application/octet-stream" }),
    );
    formData.append(
      "chatList",
      new Blob([contents.chatList], { type: "application/octet-stream" }),
    );
    formData.append(
      "profile",
      new Blob([contents.profile], { type: "application/octet-stream" }),
    );

    const response = await fetch(`/users`, {
      method: "POST",
      credentials: "same-origin",
      body: formData,
    });

    return response.status >= 200 && response.status < 300
      ? Promise.resolve()
      : Promise.reject();
  },
  findDevices: async (userId: string): Promise<EncryptedDevice[]> => {
    const response = await fetch("/users/" + userId + "/devices", {
      method: "GET",
      headers: {
        Accept: "application/json",
      },
      credentials: "same-origin",
    });
    const resolvedResponse = await resolve(response);
    return resolvedResponse.json();
  },
  loadPrivateMainKey: async (
    userId: string,
    deviceId: string,
  ): Promise<{ kid: string; encryptingDeviceId: string; key: string }> => {
    const response = await fetch(
      "/users/" + userId + "/devices/" + deviceId + "/private-keys/0",
      {
        method: "GET",
        headers: {
          Accept: "application/json",
        },
        credentials: "same-origin",
      },
    );
    const resolvedResponse = await resolve(response);
    return resolvedResponse.json();
  },
  storePrivateMainKey: async (
    userId: string,
    encryptingDeviceId: string,
    receivingDeviceId: string,
    encryptedKey: string,
  ): Promise<void> => {
    const response = await fetch(
      "/users/" + userId + "/devices/" + receivingDeviceId + "/private-keys/",
      {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
        },
        credentials: "same-origin",
        body: JSON.stringify({
          kid: "0",
          encryptingDeviceId,
          key: encryptedKey,
        }),
      },
    );
    await resolve(response);
  },
  loadPublicMainKey: async (userId: string): Promise<JsonWebKey> => {
    const response = await fetch("/users/" + userId + "/public-keys/0", {
      method: "GET",
      headers: {
        Accept: "application/json",
      },
      credentials: "same-origin",
    });
    const resolvedResponse = await resolve(response);
    return resolvedResponse.json();
  },
  loadPublicDeviceKey: async (
    userId: string,
    deviceId: string,
  ): Promise<JsonWebKey> => {
    const response = await fetch(
      "/users/" + userId + "/devices/" + deviceId + "/public-keys/0",
      {
        method: "GET",
        headers: {
          Accept: "application/json",
        },
        credentials: "same-origin",
      },
    );
    const resolvedResponse = await resolve(response);
    const json = resolvedResponse.json();
    return json;
  },
  storePublicDeviceKey: async (
    userId: string,
    deviceId: string,
    key: JsonWebKey,
  ): Promise<void> => {
    const response = await fetch(
      "/users/" + userId + "/devices/" + deviceId + "/public-keys/",
      {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
        },
        credentials: "same-origin",
        body: JSON.stringify(key),
      },
    );
    await resolve(response);
  },
  startAuthentication: async (emailAddress: string): Promise<Response> => {
    // Keyed by email, not userId: the caller has not authenticated yet and does
    // not know its own id. The server resolves the address and mails a link.
    const response = await fetch("/users/verifications", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
      },
      credentials: "same-origin",
      body: JSON.stringify({ email: emailAddress }),
    });
    return resolve(response);
  },
  requestChallenge: async (
    userId: string,
    deviceId: string,
  ): Promise<{ nonce: string; ephemeralPublicKey: JsonWebKey }> => {
    const response = await fetch(
      "/users/" + userId + "/devices/" + deviceId + "/challenges",
      {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
        },
        credentials: "same-origin",
      },
    );
    const resolvedResponse = await resolve(response);
    return resolvedResponse.json();
  },
  authenticateWithChallenge: async (
    userId: string,
    deviceId: string,
    signature: string,
    // "keep": re-bind the current session, the server keeps its trusted state.
    trustedDevice: boolean | "keep",
  ): Promise<void> => {
    const query =
      trustedDevice === "keep"
        ? "?rebind=true"
        : trustedDevice
          ? "?trusted=true"
          : "";
    const response = await fetch(
      "/users/" + userId + "/devices/" + deviceId + "/authentications" + query,
      {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
        },
        body: JSON.stringify({ signature }),
        credentials: "same-origin",
      },
    );
    await resolve(response);
  },
  // Schedules the deletion of the account (ADR 0024). The e-mail address is
  // only used for the info mail; the server stores nothing of it.
  requestAccountDeletion: async (
    userId: string,
    email: string,
  ): Promise<{ deleteAfter: string }> => {
    const response = await fetch(`/users/${userId}/deletion`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Accept: "application/json",
      },
      body: JSON.stringify({ email }),
      credentials: "same-origin",
    });
    return (await resolve(response)).json();
  },
  cancelAccountDeletion: async (userId: string): Promise<void> => {
    const response = await fetch(`/users/${userId}/deletion`, {
      method: "DELETE",
      credentials: "same-origin",
    });
    await resolve(response);
  },
  loadAccountStatus: async (
    userId: string,
  ): Promise<{ state: AccountState; deleteAfter?: string }> => {
    const response = await fetch(`/users/${userId}/status`, {
      method: "GET",
      headers: { Accept: "application/json" },
      credentials: "same-origin",
    });
    return (await resolve(response)).json();
  },
  storeDeviceInfo: async (
    userId: string,
    deviceId: string,
    encryptedInfo: string,
  ): Promise<void> => {
    const response = await fetch(`/users/${userId}/devices/${deviceId}/info`, {
      method: "PUT",
      headers: {
        "Content-Type": "application/json",
      },
      body: JSON.stringify(encryptedInfo),
      credentials: "same-origin",
    });
    await resolve(response);
  },
  loadRecoveryKey: async (
    userId: string,
    deviceId: string,
  ): Promise<string> => {
    const response = await fetch(
      `/users/${userId}/devices/${deviceId}/recovery-key`,
      {
        method: "GET",
        headers: {
          Accept: "application/json",
        },
        credentials: "same-origin",
      },
    );
    const resolvedResponse = await resolve(response);
    return resolvedResponse.json();
  },
  storeRecoveryKey: async (
    userId: string,
    deviceId: string,
    recoveryKey: string,
  ): Promise<void> => {
    const response = await fetch(
      `/users/${userId}/devices/${deviceId}/recovery-key`,
      {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
        },
        body: JSON.stringify(recoveryKey),
        credentials: "same-origin",
      },
    );
    await resolve(response);
  },
};

async function resolve(response: Response): Promise<Response> {
  return response.status >= 200 && response.status <= 300
    ? Promise.resolve(response)
    : response.status === 401
      ? Promise.reject(ResponseError.UNAUTHORIZED)
      : response.status === 403
        ? Promise.reject(ResponseError.FORBIDDEN)
        : response.status === 404
          ? Promise.reject(ResponseError.NOT_FOUND)
          : response.status === 429
            ? Promise.reject(ResponseError.TOO_MANY_REQUESTS)
            : response.status === 423
              ? Promise.reject(ResponseError.LOCKED)
              : response.status === 503
                ? Promise.reject(ResponseError.SERVICE_UNAVAILABLE)
                : Promise.reject(ResponseError.UNKNOWN);
}
