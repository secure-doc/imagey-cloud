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

import static jakarta.ws.rs.client.ClientBuilder.newClient;
import static jakarta.ws.rs.client.Entity.entity;
import static jakarta.ws.rs.core.Response.Status.BAD_REQUEST;
import static jakarta.ws.rs.core.Response.Status.CONFLICT;
import static jakarta.ws.rs.core.Response.Status.FORBIDDEN;
import static jakarta.ws.rs.core.Response.Status.INTERNAL_SERVER_ERROR;
import static jakarta.ws.rs.core.Response.Status.OK;
import static java.lang.Integer.MAX_VALUE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.apache.commons.io.FileUtils.copyDirectory;
import static org.apache.commons.io.FileUtils.deleteQuietly;
import static org.apache.commons.io.FileUtils.writeStringToFile;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.io.IOException;

import jakarta.inject.Inject;
import jakarta.ws.rs.client.Invocation.Builder;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.Response;

import org.apache.meecrowave.Meecrowave;
import org.apache.meecrowave.junit5.MonoMeecrowaveConfig;
import org.apache.meecrowave.testing.ConfigurationInject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import cloud.imagey.UserFactory;
import cloud.imagey.domain.token.TokenService;
import cloud.imagey.domain.user.DomainName;
import cloud.imagey.junit.GreenMail;

// Covers UserResource#registerUser: the self-registration guard (the authenticated principal may
// only register an account for their own userId) plus a happy path that exercises the new
// RegistrationMetadata deserialization and the toRegistration mapper end to end. The Pact contract
// only asserts a 200, so the field-level wiring is checked here.
@GreenMail
@MonoMeecrowaveConfig
public class UserResourceTest {

    private static final File TEST_DATA_DIRECTORY = new File("src/test/resources/data");
    private static final String BOUNDARY = "----ImageyTestBoundary";
    private static final String CONTENT_TYPE = "multipart/form-data; boundary=" + BOUNDARY;
    private static final String DEVICE = "2d9e9f58-2f39-408a-b3d7-e66e6a431b45";
    private static final String PUBLIC_KEY = "{\"crv\":\"P-256\",\"ext\":true,\"key_ops\":[],\"kty\":\"EC\","
        + "\"x\":\"OT9blIwjsWgWB3QjXX8wl443BWanoPRvhn546qiw3rY\","
        + "\"y\":\"D9imFHRhbrBGPyC_QPTjZBf-SVbF5a6lvVb-JczKUCM\"}";

    @ConfigurationInject
    private static Meecrowave.Builder config;
    @Inject
    @ConfigProperty(name = "root.path")
    private String rootPath;
    @Inject
    private TokenService tokenService;

    @BeforeEach
    void initializeState() throws IOException {
        File data = new File(rootPath);
        deleteQuietly(data);
        copyDirectory(TEST_DATA_DIRECTORY, data);
        deleteQuietly(new File(data, UserFactory.JOE_ID.id()));
    }

    @Test
    @DisplayName("A user cannot register an account for someone else's userId")
    public void registerDifferentUserIdFails() {
        Response response = register("00000000-0000-0000-0000-00000000dead", "AAAA");

        assertThat(response.getStatus()).isEqualTo(FORBIDDEN.getStatusCode());
    }

    @Test
    @DisplayName("Registration stores the account keys and all four bootstrapped documents")
    public void registerStoresAccountAndDocuments() {
        String joe = UserFactory.JOE_ID.id();
        Response response = register(joe, "AAAA");

        assertThat(response.getStatus()).isEqualTo(OK.getStatusCode());

        File joesData = new File(rootPath, joe);
        assertThat(new File(joesData, "public-keys/0.json")).exists();
        assertThat(new File(joesData, "devices/2d9e9f58-2f39-408a-b3d7-e66e6a431b45/public-keys/0.json")).exists();
        assertThat(new File(joesData, "devices/2d9e9f58-2f39-408a-b3d7-e66e6a431b45/private-keys/0.json")).exists();
        assertThat(new File(joesData, "devices/2d9e9f58-2f39-408a-b3d7-e66e6a431b45/info.txt")).hasContent("AAAA");
        // Settings is filed under the user's own userId, the other three under their client-generated ids.
        assertDocument(joesData, joe);
        assertDocument(joesData, "22222222-2222-2222-2222-222222222222");
        assertDocument(joesData, "33333333-3333-3333-3333-333333333333");
        assertDocument(joesData, "44444444-4444-4444-4444-444444444444");
    }

    @Test
    @DisplayName("Registration still works for clients that do not describe the device yet")
    public void registerWithoutDeviceInfo() {
        Response response = register(UserFactory.JOE_ID.id(), null);

        assertThat(response.getStatus()).isEqualTo(OK.getStatusCode());
        File device = new File(rootPath, UserFactory.JOE_ID.id() + "/devices/2d9e9f58-2f39-408a-b3d7-e66e6a431b45");
        assertThat(new File(device, "public-keys/0.json")).exists();
        assertThat(new File(device, "info.txt")).doesNotExist();
    }

    @Test
    @DisplayName("A device id must not lead into the data of another user")
    public void registerDeviceForAnotherUserFails() {
        String joe = UserFactory.JOE_ID.id();
        String mary = UserFactory.MARY_ID.id();
        // The path only resolves once the user has a device folder
        register(joe, "AAAA");
        String body = registrationBody(joe, "AAAA")
            .replace("2d9e9f58-2f39-408a-b3d7-e66e6a431b45", "../../" + mary + "/devices/planted");

        Response response = postRegistration(body);

        assertThat(new File(rootPath, mary + "/devices/planted")).doesNotExist();
        assertThat(response.getStatus()).isEqualTo(BAD_REQUEST.getStatusCode());
    }

    @Test
    @DisplayName("A document id must not lead into the data of another user")
    public void registerDocumentForAnotherUserFails() {
        String mary = UserFactory.MARY_ID.id();
        File marysSettings = new File(rootPath, mary + "/documents/" + mary + "/metadata.enc");
        String body = registrationBody(UserFactory.JOE_ID.id(), "AAAA")
            .replace("22222222-2222-2222-2222-222222222222", "../../" + mary + "/documents/" + mary);

        Response response = postRegistration(body);

        assertThat(marysSettings)
            .hasSameBinaryContentAs(new File(TEST_DATA_DIRECTORY, mary + "/documents/" + mary + "/metadata.enc"));
        assertThat(response.getStatus()).isEqualTo(BAD_REQUEST.getStatusCode());
    }

    @Test
    @DisplayName("A guest of another server cannot register an account here")
    public void registerGuestFails() {
        String joe = UserFactory.JOE_ID.id();
        String token = tokenService.generateGuestToken(UserFactory.joe(), new DomainName("https://b.example"), MAX_VALUE).token();

        Response response = request().header("Authorization", "Bearer " + token)
            .post(entity(registrationBody(joe, "AAAA"), CONTENT_TYPE));

        assertThat(response.getStatus()).isEqualTo(FORBIDDEN.getStatusCode());
        assertThat(new File(rootPath, joe + "/public-keys/0.json")).doesNotExist();
    }

    @Test
    @DisplayName("An account can be registered only once, also with the same keys")
    public void registerAgainFails() {
        String joe = UserFactory.JOE_ID.id();
        register(joe, "AAAA");
        String again = registrationBody(joe, "AAAA")
            .replace(DEVICE, "00000000-0000-4000-8000-000000000001").replace("\r\n\r\n0\r\n", "\r\n\r\n1\r\n");

        Response response = postRegistration(again);

        assertThat(response.getStatus()).isEqualTo(CONFLICT.getStatusCode());
        assertThat(new File(rootPath, joe + "/devices").list()).containsExactly(DEVICE);
        assertThat(new File(rootPath, joe + "/documents/" + joe + "/metadata.enc")).hasContent("0");
    }

    @Test
    @DisplayName("A registration that fails halfway creates no account and can be repeated with new keys")
    public void registerAgainAfterFailure() throws IOException {
        String joe = UserFactory.JOE_ID.id();
        // A file in place of the folder of the profile, so that this document cannot be stored
        File blocker = new File(rootPath, joe + "/documents/44444444-4444-4444-4444-444444444444");
        writeStringToFile(blocker, "", UTF_8);

        Response failed = register(joe, "AAAA");

        assertThat(failed.getStatus()).isEqualTo(INTERNAL_SERVER_ERROR.getStatusCode());
        assertThat(new File(rootPath, joe + "/public-keys/0.json")).doesNotExist();
        assertThat(new File(rootPath, joe + "/devices")).doesNotExist();

        deleteQuietly(blocker);
        Response repeated = postRegistration(registrationBody(joe, "AAAA")
            .replace("\"sharedKey\":\"AAAA\"", "\"sharedKey\":\"BBBB\""));

        assertThat(repeated.getStatus()).isEqualTo(OK.getStatusCode());
        File[] settingsKeys = new File(rootPath, joe + "/documents/" + joe + "/keys").listFiles();
        assertThat(settingsKeys).hasSize(1);
        assertThat(settingsKeys[0]).content().contains("BBBB").doesNotContain("AAAA");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "userId", "deviceId", "devicePublicKey", "mainPublicKey", "encryptedPrivateKey", "settingsKey",
        "documentList", "chatList", "profile"
    })
    @DisplayName("Without a required field nothing is registered")
    public void registerWithoutRequiredField(String field) {
        String joe = UserFactory.JOE_ID.id();

        Response missing = postRegistration(registrationBody(joe, "AAAA")
            .replace("\"" + field + "\":", "\"unknown\":"));
        Response empty = postRegistration(registrationBody(joe, "AAAA")
            .replace("\"" + field + "\":", "\"" + field + "\":null,\"unknown\":"));

        assertThat(missing.getStatus()).isEqualTo(BAD_REQUEST.getStatusCode());
        assertThat(empty.getStatus()).isEqualTo(BAD_REQUEST.getStatusCode());
        assertThat(new File(rootPath, joe)).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(strings = {"metadata", "settings", "documentList", "chatList", "profile"})
    @DisplayName("Without a required part nothing is registered")
    public void registerWithoutRequiredPart(String part) {
        String joe = UserFactory.JOE_ID.id();

        Response response = postRegistration(registrationBody(joe, "AAAA").replace("name=\"" + part + "\"", "name=\"unknown\""));

        assertThat(response.getStatus()).isEqualTo(BAD_REQUEST.getStatusCode());
        assertThat(new File(rootPath, joe)).doesNotExist();
    }

    @Test
    @DisplayName("Without the id of a document nothing is registered")
    public void registerWithoutDocumentId() {
        String joe = UserFactory.JOE_ID.id();

        Response response = postRegistration(registrationBody(joe, "AAAA").replace("\"id\":\"4444", "\"unknown\":\"4444"));

        assertThat(response.getStatus()).isEqualTo(BAD_REQUEST.getStatusCode());
        assertThat(new File(rootPath, joe)).doesNotExist();
    }

    private static void assertDocument(File userData, String documentId) {
        File document = new File(userData, "documents/" + documentId);
        assertThat(new File(document, "metadata.enc")).exists();
        // The wrapped key is filed under a hashed, edge-unique name (ADR 0009), not keys/{kid}.json.
        assertThat(new File(document, "keys").list()).hasSize(1);
    }

    private Response register(String userId, String deviceInfo) {
        return postRegistration(registrationBody(userId, deviceInfo));
    }

    private Response postRegistration(String body) {
        Cookie joesToken = new Cookie.Builder("token")
            .value(tokenService.generateAuthenticationToken(UserFactory.joe(), MAX_VALUE).token())
            .build();

        return request().cookie(joesToken).post(entity(body, CONTENT_TYPE));
    }

    private Builder request() {
        return newClient()
            .target("http://localhost:" + config.getHttpPort())
            .path("users")
            .request()
            .header("Origin", "https://secure-doc.store");
    }

    private static String registrationBody(String userId, String deviceInfo) {
        String metadata = "{"
            + "\"userId\":\"" + userId + "\","
            + "\"deviceId\":\"2d9e9f58-2f39-408a-b3d7-e66e6a431b45\","
            + "\"devicePublicKey\":" + PUBLIC_KEY + ","
            + "\"mainPublicKey\":" + PUBLIC_KEY + ","
            + "\"encryptedPrivateKey\":\"dummy-private-key\","
            + (deviceInfo == null ? "" : "\"deviceInfo\":\"" + deviceInfo + "\",")
            + "\"settingsKey\":{\"issuer\":\"" + userId + "\",\"kid\":\"0\",\"sharedKey\":\"AAAA\"},"
            + "\"documentList\":{\"id\":\"22222222-2222-2222-2222-222222222222\","
            + "\"key\":{\"issuer\":\"" + userId + "\",\"kid\":\"" + userId + "\",\"sharedKey\":\"AAAA\"}},"
            + "\"chatList\":{\"id\":\"33333333-3333-3333-3333-333333333333\","
            + "\"key\":{\"issuer\":\"" + userId + "\",\"kid\":\"" + userId + "\",\"sharedKey\":\"AAAA\"}},"
            + "\"profile\":{\"id\":\"44444444-4444-4444-4444-444444444444\","
            + "\"key\":{\"issuer\":\"" + userId + "\",\"kid\":\"" + userId + "\",\"sharedKey\":\"AAAA\"}}"
            + "}";
        return jsonPart("metadata", metadata)
            + binaryPart("settings", "0")
            + binaryPart("documentList", "0")
            + binaryPart("chatList", "0")
            + binaryPart("profile", "0")
            + "--" + BOUNDARY + "--\r\n";
    }

    private static String jsonPart(String name, String json) {
        return "--" + BOUNDARY + "\r\n"
            + "Content-Disposition: form-data; name=\"" + name + "\"\r\n"
            + "Content-Type: application/json\r\n\r\n"
            + json + "\r\n";
    }

    private static String binaryPart(String name, String value) {
        return "--" + BOUNDARY + "\r\n"
            + "Content-Disposition: form-data; name=\"" + name + "\"\r\n"
            + "Content-Type: application/octet-stream\r\n\r\n"
            + value + "\r\n";
    }
}
