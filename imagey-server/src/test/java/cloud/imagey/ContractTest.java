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
package cloud.imagey;

import static au.com.dius.pact.provider.junit5.HttpTestTarget.fromUrl;
import static au.com.dius.pact.provider.junitsupport.StateChangeAction.TEARDOWN;
import static cloud.imagey.ContractTest.TokenState.INVALID_TOKEN;
import static cloud.imagey.ContractTest.TokenState.NO_TOKEN;
import static cloud.imagey.ContractTest.TokenState.VALID_TOKEN;
import static cloud.imagey.domain.token.TokenService.ONE_DAY;
import static java.net.URI.create;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.Files.writeString;
import static java.util.Optional.empty;
import static org.apache.commons.io.FileUtils.copyDirectory;
import static org.apache.commons.io.FileUtils.copyFile;
import static org.apache.commons.io.FileUtils.copyURLToFile;
import static org.apache.commons.io.FileUtils.deleteQuietly;
import static org.apache.commons.io.FileUtils.writeStringToFile;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import jakarta.inject.Inject;

import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.HttpRequest;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.meecrowave.Meecrowave;
import org.apache.meecrowave.junit5.MonoMeecrowaveConfig;
import org.apache.meecrowave.testing.ConfigurationInject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestTemplate;
import org.junit.jupiter.api.extension.ExtendWith;

import au.com.dius.pact.provider.junit5.PactVerificationContext;
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider;
import au.com.dius.pact.provider.junitsupport.Provider;
import au.com.dius.pact.provider.junitsupport.State;
import au.com.dius.pact.provider.junitsupport.loader.PactFolder;
import cloud.imagey.application.authentication.RolesFilter;
import cloud.imagey.domain.document.DocumentId;
import cloud.imagey.domain.document.DocumentRepository;
import cloud.imagey.domain.encryption.EncryptedContent;
import cloud.imagey.domain.mail.Email;
import cloud.imagey.domain.token.Token;
import cloud.imagey.domain.token.TokenService;
import cloud.imagey.domain.user.AccountDeletion;
import cloud.imagey.domain.user.AccountService;
import cloud.imagey.domain.user.DeviceId;
import cloud.imagey.domain.user.RegistrationMode;
import cloud.imagey.domain.user.RegistrationSettings;
import cloud.imagey.domain.user.User;
import cloud.imagey.domain.user.UserId;
import cloud.imagey.domain.user.UserRepository;
import cloud.imagey.infrastructure.common.KeyFileCrypto;
import cloud.imagey.junit.GreenMail;

@GreenMail
@MonoMeecrowaveConfig
@Provider("imagey-server")
@PactFolder("target/pacts")
public class ContractTest {

    private static final File TEST_DATA_DIRECTORY = new File("src/test/resources/data");
    // Persona userIds, matching UserFactory and the src/test/resources/data directory names.
    private static final String MARY = UserFactory.MARY_ID.id();
    private static final String MARYS_DOCUMENTS = "users/" + MARY + "/documents/";
    private static final String JOE = UserFactory.JOE_ID.id();
    private static final String ALICE = UserFactory.ALICE_ID.id();
    private static final String LAURA = UserFactory.LAURA_ID.id();
    // mary's {"name":"Mary","email":"mary@imagey.cloud"}, encrypted under the key of her chat with alice
    // ("chat-mary", ADR 0015/0016).
    private static final String MARYS_CONTACT_INFO
        = "PS088SPWu7mQlNhICLrcw3+0RzLPQgqNHdCfIgZBLFm0QFJCx76TFYJ/xIO5+2hDN3dgVtzJD1nsLBvcq2Yw+xVnQjQ9c0g=";
    // Bill's public key below matches TestData.bill.publicMainKey in imagey-web's setup.ts -
    // several Pact interactions assert its exact JWK content, not just its shape.
    private static final String BILLS_PUBLIC_KEY = "{"
        + "\"crv\":\"P-256\",\"ext\":true,\"key_ops\":[],\"kty\":\"EC\","
        + "\"x\":\"nwGwyL6D7-mpGv3ahjdgFz7-FxEFSZZqWio5TvGEHWc\","
        + "\"y\":\"ubcX2RHk7odTGx6g7dgJpkhEBjzJ8YQ5q0wqtQc9Umc\""
        + "}";
    @ConfigurationInject
    private static Meecrowave.Builder config;
    @Inject
    @ConfigProperty(name = "root.path")
    private String rootPath;
    @Inject
    private TokenService tokenService;
    @Inject
    private DocumentRepository documentRepository;
    @Inject
    private KeyFileCrypto keyFileCrypto;
    @Inject
    private RolesFilter rolesFilter;
    @Inject
    private AccountService accountService;
    @Inject
    private UserRepository userRepository;
    @Inject
    private RegistrationSettings registrationSettings;

    private TokenState tokenState = VALID_TOKEN;
    private User user;
    // The device the session cookie is bound to (ADR 0018); empty like a session from an emailed link.
    private Optional<DeviceId> sessionDevice = Optional.empty();
    // When the session's device challenge was answered (ADR 0024); empty like a session from an emailed link.
    private Optional<Instant> sessionAuthTime = Optional.empty();

    // The next test class shares this server: it must not find an account that is still remembered as locked.
    @AfterEach
    void forgetLockedAccounts() {
        accountService.clearCache();
    }

    @BeforeEach
    void before(PactVerificationContext context) throws IOException {
        sessionDevice = Optional.empty();
        sessionAuthTime = Optional.empty();
        accountService.clearCache();
        // Interactions run against an open server unless a provider state says otherwise.
        registrationSettings.useMode(RegistrationMode.OPEN);
        // The data directory is reset below, but RolesFilter caches positive membership decisions:
        // without this, a grant from an earlier interaction ("Mary has shared a document with
        // alice") would leak into later ones, depending on the order the pact lists them in.
        rolesFilter.clearMembershipCache();
        context.setTarget(fromUrl(create("http://localhost:" + config.getHttpPort()).toURL()));
        File data = new File(rootPath);
        if (data.exists()) {
            deleteQuietly(data);
        }
        copyDirectory(TEST_DATA_DIRECTORY, data);
        // Joe does not exist by default - src/test/resources/data/35c34cb3-559d-4001-a67b-23259e45e69e only models an
        // already-registered account (settings/document-list/chat-list documents and their keys),
        // which is wrong for the registration-flow interactions ("verify his email", "register joe").
        // Interactions that DO need him already registered opt in via @State("Joe is registered").
        deleteQuietly(new File(data, "35c34cb3-559d-4001-a67b-23259e45e69e"));
    }

    @TestTemplate
    @ExtendWith(PactVerificationInvocationContextProvider.class)
    void contracts(PactVerificationContext context, HttpRequest request) {
        Optional<Token> token = generateToken(request);
        token.ifPresent(t -> request.addHeader("Cookie", "token=" + t.token()));
        request.setHeader("Origin", "https://secure-doc.store");
        if (request instanceof ClassicHttpRequest updatableRequest) {
            String path = request.getPath();
            String method = request.getMethod();

            if ("POST".equals(method) && path.endsWith("/documents")) {
                // The new document lands in the caller's tree; the folder it is added to belongs to
                // metadata.folderOwner (the caller, for one's own folders). The consumer contract
                // only pins the multipart content type and the 201 + Location response, so the exact
                // ids here are free - we just make the referenced folder exist for the caller.
                User owner = extractUser(request).orElseThrow();
                DocumentId folderId = new DocumentId("00000000-0000-0000-0000-0000000f01de");
                documentRepository.persist(owner, folderId, new EncryptedContent("folder".getBytes(UTF_8)));
                String folderETag = documentRepository.getETag(owner, folderId).orElseThrow();

                String boundary = "----WebKitFormBoundary";
                request.setHeader("Content-Type", "multipart/form-data; boundary=" + boundary);
                String metadata = "{\"folderOwner\":\"" + owner.id().id() + "\","
                    + "\"folderId\":\"" + folderId.id() + "\","
                    + "\"folderETag\":\"" + folderETag + "\","
                    + "\"documentId\":\"11111111-1111-1111-1111-111111111111\","
                    + "\"key\":{\"issuer\":\"" + owner.id().id() + "\","
                    + "\"kid\":\"" + folderId.id() + "\",\"sharedKey\":\"AAAA\"}}";
                String dummyBody = "--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"metadata\"\r\n"
                    + "Content-Type: application/json\r\n\r\n"
                    + metadata + "\r\n"
                    + "--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"folder\"\r\n"
                    + "Content-Type: application/octet-stream\r\n\r\n"
                    + "0\r\n"
                    + "--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"document\"\r\n"
                    + "Content-Type: application/octet-stream\r\n\r\n"
                    + "0\r\n"
                    + "--" + boundary + "--\r\n";
                updatableRequest.setEntity(new StringEntity(dummyBody));
            } else if ("POST".equals(method) && path.equals("/users")) {
                // extractUser() defaults to joe's userId when the path carries no id segment
                // (true for POST /users itself), so the token used for this request is always his -
                // metadata.userId below has to match that for registerUser's self-registration check
                // to pass. The body is one JSON "metadata" part plus the four encrypted document
                // blobs as binary parts (see UserResource#registerUser / RegistrationMetadata).
                String boundary = "----WebKitFormBoundary";
                request.setHeader("Content-Type", "multipart/form-data; boundary=" + boundary);
                String dummyKey = "{\"crv\":\"P-256\",\"ext\":true,\"key_ops\":[],\"kty\":\"EC\","
                    + "\"x\":\"OT9blIwjsWgWB3QjXX8wl443BWanoPRvhn546qiw3rY\","
                    + "\"y\":\"D9imFHRhbrBGPyC_QPTjZBf-SVbF5a6lvVb-JczKUCM\"}";
                String joeKey = "{\"issuer\":\"" + JOE + "\",\"kid\":\"" + JOE + "\",\"sharedKey\":\"AAAA\"}";
                String metadata = "{"
                    + "\"userId\":\"" + JOE + "\","
                    + "\"deviceId\":\"2d9e9f58-2f39-408a-b3d7-e66e6a431b45\","
                    + "\"devicePublicKey\":" + dummyKey + ","
                    + "\"mainPublicKey\":" + dummyKey + ","
                    + "\"encryptedPrivateKey\":\"dummy-private-key\","
                    + "\"deviceInfo\":\"AAAA\","
                    + "\"settingsKey\":{\"issuer\":\"" + JOE + "\",\"kid\":\"0\",\"sharedKey\":\"AAAA\"},"
                    + "\"documentList\":{\"id\":\"22222222-2222-2222-2222-222222222222\",\"key\":" + joeKey + "},"
                    + "\"chatList\":{\"id\":\"33333333-3333-3333-3333-333333333333\",\"key\":" + joeKey + "},"
                    + "\"profile\":{\"id\":\"44444444-4444-4444-4444-444444444444\",\"key\":" + joeKey + "}"
                    + "}";
                String dummyBody = "--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"metadata\"\r\n"
                    + "Content-Type: application/json\r\n\r\n"
                    + metadata + "\r\n"
                    + binaryPart(boundary, "settings")
                    + binaryPart(boundary, "documentList")
                    + binaryPart(boundary, "chatList")
                    + binaryPart(boundary, "profile")
                    + "--" + boundary + "--\r\n";
                updatableRequest.setEntity(new StringEntity(dummyBody));
            } else if ("GET".equals(method) && path.startsWith("/invitations/")) {
                // The consumer pins only the shape of the emailed link (any token) and of the
                // 302 it produces. Point the request at a real, valid invitation token carrying
                // joe as subject.
                Token invitationToken = tokenService.generateInvitationToken(
                    new Email("joe@imagey.cloud"), ONE_DAY);
                updatableRequest.setUri(create("http://localhost:" + config.getHttpPort()
                    + "/invitations/" + invitationToken.token() + "?invited-by=d20cf443-4f96-418f-a957-c8cbef8677c3"));
            } else {
                prepareWrite(updatableRequest, method, path);
            }
        }
        context.verifyInteraction();
    }

    private void prepareWrite(ClassicHttpRequest request, String method, String path) {
        if ("POST".equals(method) && path.endsWith("/messages")) {
            // The consumer cannot pin the content, it is encrypted with a random iv
            request.setEntity(new StringEntity("encrypted-content"));
        } else if (path.contains(MARYS_DOCUMENTS)) {
            prepareDocumentWrite(request, method, path);
        }
    }

    // The consumer pins neither the encrypted metadata nor, for every document, a state in which it exists.
    private void prepareDocumentWrite(ClassicHttpRequest request, String method, String path) {
        // {documentId}, {documentId}/files/{contentId}, {documentId}/keys, ...
        String[] segments = path.substring(path.indexOf(MARYS_DOCUMENTS) + MARYS_DOCUMENTS.length()).split("/");
        User mary = new User(new UserId(MARY));
        DocumentId documentId = new DocumentId(segments[0]);
        if ("PUT".equals(method) && segments.length == 1) {
            request.setEntity(new StringEntity("metadata"));
            documentRepository.getETag(mary, documentId)
                .ifPresent(etag -> request.setHeader("If-Match", "\"" + etag + "\""));
        } else if ("PUT".equals(method) && "files".equals(segments[1])
            || "POST".equals(method) && "keys".equals(segments[1])) {
            documentRepository.persistIfAbsent(mary, documentId, new EncryptedContent("metadata".getBytes(UTF_8)));
        }
    }

    // Files a wrapped key the way DocumentRepository.create does (hashed, edge-unique file name +
    // salted witness, ADR 0009) - the raw keys/{kid}.json shape is gone. Overwrites an existing
    // fixture key (unlike the write-once production path) so a state can restate a document's key.
    private void writeKey(String ownerId, String documentId, String issuer, String kid, String sharedKey) {
        byte[] salt = keyFileCrypto.randomSalt();
        String json = "{\"salt\":\"" + java.util.Base64.getEncoder().encodeToString(salt)
            + "\",\"witness\":\"" + keyFileCrypto.witness(salt, issuer, kid)
            + "\",\"sharedKey\":\"" + sharedKey + "\"}";
        File keyFile = new File(new File(rootPath, ownerId),
            "documents/" + documentId + "/keys/" + keyFileCrypto.fileName(documentId, kid));
        try {
            writeStringToFile(keyFile, json, UTF_8);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static String binaryPart(String boundary, String name) {
        return "--" + boundary + "\r\n"
            + "Content-Disposition: form-data; name=\"" + name + "\"\r\n"
            + "Content-Type: application/octet-stream\r\n\r\n"
            + "0\r\n";
    }

    void joeExists() throws IOException {
        File joesData = new File(rootPath, "35c34cb3-559d-4001-a67b-23259e45e69e");
        joesData.mkdirs();

        File documents = new File(joesData, "documents");
        File settingsDoc = new File(documents, "35c34cb3-559d-4001-a67b-23259e45e69e");
        settingsDoc.mkdirs();
        writeStringToFile(new File(settingsDoc, "metadata.enc"), "{}", UTF_8);
        // The settings document's self-key is filed under kid "0" (matching the public/private
        // key versioning convention), not the owner's userId.
        writeKey("35c34cb3-559d-4001-a67b-23259e45e69e", "35c34cb3-559d-4001-a67b-23259e45e69e",
            "35c34cb3-559d-4001-a67b-23259e45e69e", "0", "ZHVtbXk=");

        File devices = new File(joesData, "devices");
        devices.mkdirs();

        File device = new File(devices, "2d9e9f58-2f39-408a-b3d7-e66e6a431b45");
        device.mkdirs();

        File joesPublicKeys = new File(joesData, "public-keys");
        joesPublicKeys.mkdirs();
        File joesPublicKey = new File(joesPublicKeys, "0.json");
        copyURLToFile(ContractTest.class.getResource("/data/d20cf443-4f96-418f-a957-c8cbef8677c3/public-keys/0.json"), joesPublicKey);

        File publicKeys = new File(device, "public-keys");
        publicKeys.mkdirs();
        File publicKey = new File(publicKeys, "0.json");
        copyURLToFile(ContractTest.class.getResource(
            "/data/d20cf443-4f96-418f-a957-c8cbef8677c3/devices/1fd4f9f5-4b06-4cf3-8e86-a2e609a8e30c/public-keys/0.json"),
            publicKey);

        File privateKeys = new File(device, "private-keys");
        privateKeys.mkdirs();
        File privateKey = new File(privateKeys, "0.json");
        copyURLToFile(ContractTest.class.getResource(
            "/data/d20cf443-4f96-418f-a957-c8cbef8677c3/devices/1fd4f9f5-4b06-4cf3-8e86-a2e609a8e30c/private-keys/0.json"),
            privateKey);
    }

    @State("joe is logged in")
    void joeIsLoggedIn() throws URISyntaxException, IOException {
        tokenState = VALID_TOKEN;
        user = null;

        joeExists();

        // As the frontend tests map most legacy states to 'joe is logged in',
        // we must set up the data for Mary and Alice as well.
        maryHasUploadedDocument();
        maryHasChatWithAlice();
        aliceExists();
        aliceHasChatWithMary();
        aRequestToReceiveMessagesWithSharedDoc();
        aRequestToLoadSharedKeyAsRecipient();
        setupMarysSecondDevice();
    }

    @State("User is unauthenticated")
    void unauthenticated() throws URISyntaxException, IOException {
        user = null;
        tokenState = NO_TOKEN;
        joeExists();
    }

    @State("marys second device registered")
    void marysSecondDeviceRegistered() throws URISyntaxException, IOException {
        tokenState = VALID_TOKEN;
        user = new User(new UserId("d20cf443-4f96-418f-a957-c8cbef8677c3"));

        setupMarysSecondDevice();
    }

    private void setupMarysSecondDevice() throws IOException {
        File marysData = new File(rootPath, "d20cf443-4f96-418f-a957-c8cbef8677c3");

        File marysInvitationsIncoming = new File(new File(marysData, "invitations"), "incoming");
        new File(marysInvitationsIncoming, "10ad1cce-816b-4e12-b94d-7ef824c0d162").mkdirs();
        new File(marysInvitationsIncoming, "bob@imagey.cloud").mkdirs();
        File marysDevices = new File(marysData, "devices");
        File secondDevice = new File(marysDevices, "00b7d225-202c-4ab9-8efc-36e6f3afb169");
        if (!secondDevice.exists()) {
            secondDevice.mkdirs();
        }
        File firstDevice = new File(marysDevices, "1fd4f9f5-4b06-4cf3-8e86-a2e609a8e30c");
        if (!firstDevice.exists()) {
            firstDevice.mkdirs();
        }
        File firstPublicKeyDir = new File(firstDevice, "public-keys");
        if (!firstPublicKeyDir.exists()) {
            firstPublicKeyDir.mkdirs();
        }
        File firstPublicKey = new File(firstPublicKeyDir, "0.json");
        copyURLToFile(ContractTest.class.getResource(
            "/data/d20cf443-4f96-418f-a957-c8cbef8677c3/devices/1fd4f9f5-4b06-4cf3-8e86-a2e609a8e30c/public-keys/0.json"), firstPublicKey);
        File secondPublicKeyDir = new File(secondDevice, "public-keys");
        if (!secondPublicKeyDir.exists()) {
            secondPublicKeyDir.mkdirs();
        }
        File secondPublicKey = new File(secondPublicKeyDir, "0.json");
        copyURLToFile(ContractTest.class.getResource("/second-device-public-key.json"), secondPublicKey);
        copyURLToFile(ContractTest.class.getResource("/second-device-info.txt"), new File(secondDevice, "info.txt"));

    }

    // Mary's first device is activated by the fixture data, her second one is not (ADR 0018).
    @State("mary is signed in with her first device")
    void maryIsSignedInWithHerFirstDevice() {
        sessionDevice = Optional.of(new DeviceId("1fd4f9f5-4b06-4cf3-8e86-a2e609a8e30c"));
        sessionAuthTime = Optional.of(Instant.now());
    }

    // ADR 0024: mary asked for the deletion of her account a moment ago.
    @State("marys account is scheduled for deletion")
    void marysAccountIsScheduledForDeletion() {
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        userRepository.scheduleDeletion(getMary(), new AccountDeletion(now, now.plusSeconds(30L * 24 * 3600),
            "index/email-hash/gPmIq4kkX8sWC5LzAQEEbLnh56p5zon52dEVv30cL4k", false));
        accountService.clearCache();
    }

    // ADR 0024: alice owns chat-mary, mary is a member of it, and alice has asked for the deletion of her account.
    @State("alice is deleting her account and mary is a member of her chat")
    void aliceIsDeletingHerAccount() throws IOException {
        maryHasChatWithAlice();
        aliceExists();
        aliceHasChatWithMary();
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        userRepository.scheduleDeletion(UserFactory.alice(), new AccountDeletion(now, now.plusSeconds(30L * 24 * 3600),
            "index/email-hash/alice", false));
        accountService.clearCache();
    }

    @State("alice is deleting her account and laura adopted the chat")
    void lauraAdoptedAlicesChat() throws IOException {
        aliceIsDeletingHerAccount();
        writeStringToFile(new File(getAlicesData(), "documents/chat-mary/moved-to.json"),
            "{\"owner\":\"" + UserFactory.LAURA_ID.id() + "\"}", UTF_8);
    }

    @State("mary is signed in with her second device")
    void maryIsSignedInWithHerSecondDevice() {
        sessionDevice = Optional.of(new DeviceId("00b7d225-202c-4ab9-8efc-36e6f3afb169"));
    }

    @State("marys second device registered without info")
    void marysSecondDeviceRegisteredWithoutInfo() throws URISyntaxException, IOException {
        marysSecondDeviceRegistered();
        deleteQuietly(new File(rootPath, "d20cf443-4f96-418f-a957-c8cbef8677c3/devices/00b7d225-202c-4ab9-8efc-36e6f3afb169/info.txt"));
    }

    @State("marys second device registered with recovery key")
    void marysSecondDeviceRegisteredWithRecoveryKey() throws URISyntaxException, IOException {
        marysSecondDeviceRegistered();
        File marysData = new File(rootPath, "d20cf443-4f96-418f-a957-c8cbef8677c3");
        File marysDevices = new File(marysData, "devices");
        File firstDevice = new File(marysDevices, "1fd4f9f5-4b06-4cf3-8e86-a2e609a8e30c");
        File recoveryKeyFile = new File(firstDevice, "recovery-key.txt");
        writeString(recoveryKeyFile.toPath(), "\"any-recovery-key\"");
    }

    @State("mary has no contacts and a contact request from bill")
    void maryHasNoContactsAndBillRequest() throws IOException {
        File marysContactRequests = getMarysContactRequests();
        deleteQuietly(marysContactRequests);
        marysContactRequests.mkdirs();
        // A ContactExchange as ContactRepository.persist actually writes it (JSON, one file per
        // counterpart) - bill invited mary, still INVITED: the chatId bill chose is set (ADR 0015),
        // the sharedKey only comes with mary's acceptance.
        writeStringToFile(new File(marysContactRequests, "a358c2ed-07d4-4a25-a7db-d860d5c0b895.json"),
            "{\"inviter\":\"a358c2ed-07d4-4a25-a7db-d860d5c0b895\",\"invitee\":\"d20cf443-4f96-418f-a957-c8cbef8677c3\","
            + "\"status\":\"INVITED\",\"publicKey\":" + BILLS_PUBLIC_KEY + ","
            + "\"chatId\":\"chat-bill-invited-mary\",\"sharedKey\":null,\"publicProfileId\":\"bills-public-profile-id\","
            // {"name":"Bill","email":"bill@imagey.cloud"}, encrypted for mary@imagey.cloud (ADR 0016).
            + "\"contactInfo\":\"Yk3/WwuoCnnHaA3q3UOgYNIvqbTVFEnBYIRUhTjMZ8ZokKTXo0toexHtRJRgm0+woiZYNs3/Rb4WQL6qS8dlKW4olQYgL44=\"}",
            UTF_8);
    }

    @State("registration mode is invite")
    void registrationModeIsInvite() {
        registrationSettings.useMode(RegistrationMode.INVITE);
    }

    @State("registration mode is closed")
    void registrationModeIsClosed() {
        registrationSettings.useMode(RegistrationMode.CLOSED);
    }

    // Restores the exact fixture @BeforeEach normally excludes by default (see above) - settings
    // document, fresh document-list (id 22222222-...) and fresh chat-list (id 33333333-...), each
    // with their keys - for the handful of interactions that run against an already-registered joe.
    @State("Joe is registered")
    void joeIsRegistered() throws IOException {
        copyDirectory(new File(TEST_DATA_DIRECTORY, JOE), new File(rootPath, JOE));
    }

    @State("mary has invited joe")
    void maryHasInvitedJoe() throws IOException {
        // Joe doesn't exist as a registered user yet at this point (see "a request of joe to
        // accept marys invitation on registration" - he registers via POST /users earlier in
        // the same flow) - but ContactService.invite already writes the pending invitation
        // under his (future) home directory when mary sends it, exactly like this, so it's
        // waiting for him the moment he registers and accepts it.
        File joesContactRequests = new File(new File(rootPath, "35c34cb3-559d-4001-a67b-23259e45e69e"), "contact-requests");
        deleteQuietly(joesContactRequests);
        joesContactRequests.mkdirs();
        writeStringToFile(new File(joesContactRequests, "d20cf443-4f96-418f-a957-c8cbef8677c3.json"),
            "{\"inviter\":\"d20cf443-4f96-418f-a957-c8cbef8677c3\",\"invitee\":\"35c34cb3-559d-4001-a67b-23259e45e69e\","
            + "\"status\":\"INVITED\",\"publicKey\":{"
            + "\"crv\":\"P-256\",\"ext\":true,\"key_ops\":[],\"kty\":\"EC\","
            + "\"x\":\"OT9blIwjsWgWB3QjXX8wl443BWanoPRvhn546qiw3rY\","
            + "\"y\":\"D9imFHRhbrBGPyC_QPTjZBf-SVbF5a6lvVb-JczKUCM\"},"
            + "\"chatId\":\"chat-mary-invited-joe\",\"sharedKey\":null,\"publicProfileId\":null,"
            // {"name":"Mary","email":"mary@imagey.cloud"}, encrypted for joe@imagey.cloud (ADR 0016).
            + "\"contactInfo\":\"pusvktL15ZR9QuM5BzVTDDERa5pGEtNEoGBVy8N2bC2e+tZxkgrHpLfjtOxvu3ancoT4eT9YVwQK3VpJYNZYuo15txuxfbY=\"}",
            UTF_8);
    }

    @State("mary has no contacts and bill has accepted marys invitation")
    void maryHasNoContactsAndBillAcceptedInvitation() throws IOException {
        maryHasNoContactsAndBillAcceptedInvitation("chat-bill-for-mary");
    }

    @State("mary has no contacts and bill has accepted marys invitation for a failing confirm")
    void maryHasNoContactsAndBillAcceptedInvitationForAFailingConfirm() throws IOException {
        // Same fixture as above, just under the distinct chatId "chats.test.ts"'s "pick up an
        // accepted invitation fails when confirming receipt fails" uses (see
        // prepareMarysAcceptedContactRequest) - the public-profile documents that scenario also
        // mocks (mary's own, dynamically-id'd) are covered separately by the generic "a document
        // exists" state (see aDocumentExists), not by this one.
        maryHasNoContactsAndBillAcceptedInvitation("chat-bill-for-mary-failing-confirm");
    }

    @State("mary has created the chat with bill but not confirmed receipt")
    void maryHasCreatedTheChatWithBill() throws IOException {
        // A previous pick-up created the chat document in mary's tree (ADR 0015 leg 3), but its
        // confirm-receipt failed - the exchange is still ACCEPTED.
        maryHasNoContactsAndBillAcceptedInvitation("chat-bill-for-mary-retry");
        copyFile(new File(getMarysDocuments(), "9c59a4f3-ae55-4c4b-9e4a-2079a2446738/metadata.enc"),
            new File(getMarysDocuments(), "chat-bill-for-mary-retry/metadata.enc"));
    }

    @State("mary accepted an invitation from alice, chat not created yet")
    void maryAcceptedAlicesInvitation() throws IOException {
        // ADR 0015 leg 2 done, leg 3 not yet: the exchange is ACCEPTED, but alice has not created the
        // chat document - mary is a provisional member of its messages only. Every request of this
        // state is made by mary, also those addressing alice's tree.
        user = getMary();
        String exchange = "{\"inviter\":\"" + ALICE + "\",\"invitee\":\"" + MARY + "\","
            + "\"status\":\"ACCEPTED\",\"publicKey\":" + BILLS_PUBLIC_KEY + ","
            + "\"chatId\":\"chat-alice-pending\",\"sharedKey\":\"bWFyeXMtd3JhcHBlZC1jaGF0LWtleQ==\","
            // mary's {"name":"Mary","email":"mary@imagey.cloud"}, encrypted under the chat key (ADR 0016).
            + "\"publicProfileId\":null,\"contactInfo\":"
            + "\"51+L6wiIUwkkPOMV8oUkHoU6daUN44WdsndFm94C7V6GXy9g5f8uj8rfA9e1zQ16iM11IvqVDvIF2OK4IOarD3QVWdOO7dQ=\"}";
        writeStringToFile(new File(getMarysContactRequests(), ALICE + ".json"), exchange, UTF_8);
        writeStringToFile(new File(getAlicesData(), "contact-requests/" + MARY + ".json"), exchange, UTF_8);
    }

    // A completed handshake (ADR 0015 leg 3 done), stored in both trees like ContactRepository.persist
    // does; sharedKey is the invitee's key entry the server filed under the chat document, contactInfo
    // the invitee's name and address encrypted under the chat key (ADR 0016).
    private void writeReceivedExchange(
        String inviter, String invitee, String chatId, String sharedKey, String contactInfo) throws IOException {
        String exchange = "{\"inviter\":\"" + inviter + "\",\"invitee\":\"" + invitee + "\","
            + "\"status\":\"RECEIVED\",\"publicKey\":" + BILLS_PUBLIC_KEY + ","
            + "\"chatId\":\"" + chatId + "\",\"sharedKey\":\"" + sharedKey + "\","
            + "\"publicProfileId\":null,\"contactInfo\":\"" + contactInfo + "\"}";
        writeStringToFile(new File(rootPath, inviter + "/contact-requests/" + invitee + ".json"), exchange, UTF_8);
        writeStringToFile(new File(rootPath, invitee + "/contact-requests/" + inviter + ".json"), exchange, UTF_8);
    }

    private void maryHasNoContactsAndBillAcceptedInvitation(String chatId) throws IOException {
        File marysContactRequests = getMarysContactRequests();
        deleteQuietly(marysContactRequests);
        marysContactRequests.mkdirs();
        // Mary invited bill (see ContactService.acceptInvitation) and he already accepted -
        // chatId/sharedKey (bill's own wrapped chat key entry) are set, but mary hasn't created the
        // chat nor confirmed receipt yet (see "a request of mary to confirm receipt of bills
        // contact"). Once she does, this transitions to RECEIVED and stops showing up (see
        // ContactRepository.isActionableFor).
        writeStringToFile(new File(marysContactRequests, "a358c2ed-07d4-4a25-a7db-d860d5c0b895.json"),
            "{\"inviter\":\"d20cf443-4f96-418f-a957-c8cbef8677c3\",\"invitee\":\"a358c2ed-07d4-4a25-a7db-d860d5c0b895\","
            + "\"status\":\"ACCEPTED\",\"publicKey\":" + BILLS_PUBLIC_KEY + ","
            + "\"chatId\":\"" + chatId + "\",\"sharedKey\":"
            + "\"5g3Pwjzwg5gFdJ1VLcsU/3oWZoZsdpeZJ/1dstB/y/tYRXjeWojoXV30BE3WWoMqGr4vo/"
            + "GywXw7XrOtDE95dVDHqrZwmjZ6fn0ux8HA2u5F2VcQh6mX2LnkqCoQnMIVCwheSlJaQ0Wx1ulCdW06MgO"
            + "+yMugMY/jae47T8Hu7fgKooQ+HbZl637mOULWTjzG6CCPnmpu\",\"publicProfileId\":null,"
            // Bill's name and address, encrypted under the chat key (ADR 0016) - opaque to the server.
            + "\"contactInfo\":\"LtzgPDOqmlmZrGsA68kHs5kDwdY1yRgTo06j4INu//BV48sRObbq2GlQU3v34/dzxXSzhnWm1MIzOhYbUNRXPaLN/Rchg1c=\"}",
            UTF_8);
    }

    @State("mary has no contacts")
    void maryHasNoContacts() throws IOException {
        deleteQuietly(new File(getMarysData(), "contact-requests"));
    }

    @State("Mary has a profile picture")
    void maryHasAProfilePicture() throws IOException {
        // The profile document (9b71fa98-...) already exists as a fixture; only its picture
        // content file is added here. Reuse a real encrypted fixture so Pact's octet-stream
        // content sniffing sees binary data (the body itself is not byte-compared).
        File profilePicture = new File(getMarysDocuments(),
            "9b71fa98-8616-4222-b03e-d189289ccbd0/files/1f6386d5-cbed-48c3-9ed1-f8e4c1445223");
        copyFile(new File(getMarysDocuments(), "9c59a4f3-ae55-4c4b-9e4a-2079a2446738/metadata.enc"), profilePicture);
    }

    @State("a document exists")
    void aDocumentExists(Map<String, Object> params) throws IOException {
        // Generic counterpart to the persona-specific states above, for documents whose id is
        // generated at test-run time by imagey-web's setup.ts (see mockOwnedDocument) rather than
        // being one of the fixed ids baked into src/test/resources/data - e.g. a contact's
        // public-profile document, reachable via the "member" role by a direct grant
        // (issuer == kid == caller), or a race-condition "winning" public profile a test invents
        // on the fly.
        String ownerId = (String) params.get("ownerId");
        String documentId = (String) params.get("documentId");
        String kid = (String) params.get("kid");
        String issuer = (String) params.get("issuer");
        File documentDir = new File(new File(rootPath, ownerId), "documents/" + documentId);
        // Reuse a real encrypted fixture so Pact's octet-stream content sniffing sees genuine
        // binary data (the body itself is not byte-compared, see maryHasAProfilePicture above).
        File fixtureContent = new File(getMarysDocuments(), "9c59a4f3-ae55-4c4b-9e4a-2079a2446738/metadata.enc");
        copyFile(fixtureContent, new File(documentDir, "metadata.enc"));
        writeKey(ownerId, documentId, issuer, kid, "ZHVtbXk=");
        Object fileId = params.get("fileId");
        if (fileId != null) {
            copyFile(fixtureContent, new File(documentDir, "files/" + fileId));
        }
    }

    // Generic counterpart to "a document exists" for a document's messages sub-resource (ADR 0019
    // group messages, or any other chat/group whose id is generated at test-run time) - the
    // content is opaque to the server and not byte-compared, only its presence/count and `sender`
    // matter to a consumer's matchers.
    // The n-th message of the fixed timeline of the frontend tests (testdata.ts messageId): ids look
    // like the server's own - "<epoch millis>-<uuid>" - one second apart, so they sort by n.
    private static String messageId(int n) {
        return (1791291669481L + n * 1000L) + "-00000000-0000-4000-8000-" + String.format("%012d", n);
    }

    @State("a document has messages")
    void aDocumentHasMessages(Map<String, Object> params) throws IOException {
        String ownerId = (String) params.get("ownerId");
        String documentId = (String) params.get("documentId");
        String sender = (String) params.get("sender");
        int count = ((Number) params.getOrDefault("count", 1)).intValue();
        File messagesDir = new File(new File(new File(rootPath, ownerId), "documents/" + documentId), "messages");
        deleteQuietly(messagesDir);
        messagesDir.mkdirs();
        for (int i = 1; i <= count; i++) {
            String id = messageId(i);
            writeStringToFile(new File(messagesDir, id + ".json"),
                "{\"id\":\"" + id + "\",\"sender\":\"" + sender + "\",\"channel\":\""
                + sender + ":" + ownerId + "\",\"content\":\"AAAA\"}",
                UTF_8);
        }
    }

    // Messages with explicit ids and (optional) server timestamps, e.g. for day separators
    // (ADR 0021); `messages` is a list of {id, timestamp?}.
    @State("a document has messages with timestamps")
    void aDocumentHasMessagesWithTimestamps(Map<String, Object> params) throws IOException {
        String ownerId = (String) params.get("ownerId");
        String documentId = (String) params.get("documentId");
        String sender = (String) params.get("sender");
        File messagesDir = new File(new File(new File(rootPath, ownerId), "documents/" + documentId), "messages");
        deleteQuietly(messagesDir);
        messagesDir.mkdirs();
        for (Object entry : (java.util.List<?>) params.get("messages")) {
            Map<?, ?> message = (Map<?, ?>) entry;
            String id = (String) message.get("id");
            Object timestamp = message.get("timestamp");
            writeStringToFile(new File(messagesDir, id + ".json"),
                "{" + (timestamp == null ? "" : "\"timestamp\":\"" + timestamp + "\",")
                + "\"sender\":\"" + sender + "\",\"content\":\"AAAA\"}",
                UTF_8);
        }
    }

    @State("mary has no documents")
    void maryHasNoDocuments() throws IOException {
        File marysDocuments = getMarysDocuments();
        if (marysDocuments.exists()) {
            deleteQuietly(marysDocuments);
        }
    }

    @State("mary has a folder")
    void maryHasAFolder() throws IOException {
        maryHasNoDocuments();
        File folder = new File(getMarysDocuments(), "folder-uuid-1234");
        folder.mkdirs();
        File metadataEnc = new File(folder, "metadata.enc");
        java.nio.file.Files.write(metadataEnc.toPath(),
            java.util.Base64.getDecoder().decode("9rqYm7w6z5rfLM7bvp9qU1uFNQfLzcO0OPAz39BJFvLcx+1KdPuRs+ZVQCgQHdU"
            + "+B6YbHY4lHAlmLGLsx6xm9t7psn+LXqGfuNAZKhQUDG4XxWHFrMg1eB5JyKeM8GQYzysFgWo7gz1U"
            + "+Ly+2D6XSxCaFmmuBQ29zD9U0P8TO38KpXWX"));
        writeKey("d20cf443-4f96-418f-a957-c8cbef8677c3", "folder-uuid-1234",
            "d20cf443-4f96-418f-a957-c8cbef8677c3", "root-folder-id",
            "DpZid3W9uclNjSCcWaGqvtETZuImyP+xISDVpXHVoUjkoC/vwUqAtLpv2IW/vB0Gs64fd"
            + "RYqK2Gf4RC6QJmYS1w9C3AsONu2EcYA0BOo1kOC8b22uYNR5Ikt0QaIjr5V6VGGjWY15ah66"
            + "nqfCR3iFepNR2XMqHZnPREyuJdHDCMNbnxqHxf9dpJ3TlCbTqe4JwOMCp41");
    }

    @State("Mary has a chat with alice")
    void maryHasChatWithAlice() throws IOException {
        // Mary's side of the one chat between mary and alice (see "Alice has a chat with mary"):
        // alice invited mary and owns chat-mary, mary reaches it as a member through her own
        // invitee key entry in alice's tree. Every request of this state is made by mary, also
        // those addressing alice's tree.
        user = getMary();
        writeReceivedExchange(ALICE, MARY, "chat-mary", "aW52aXRlZS13cmFwcGVkLWNoYXQta2V5LW1hcnk=", MARYS_CONTACT_INFO);
    }

    @State("marys second device unlocked")
    void marysSecondDeviceUnlocked() throws URISyntaxException, IOException {
        marysSecondDeviceRegistered();
        // Mary's documents (settings/chats/documents-root) are deliberately left in place -
        // App.tsx re-fetches them right after unlock, so the "get the chats document" /
        // "get the fresh document list" interactions that pair with this state need them.
        File marysData = new File(rootPath, "d20cf443-4f96-418f-a957-c8cbef8677c3");
        File marysDevices = new File(marysData, "devices");
        File secondDevice = new File(marysDevices, "00b7d225-202c-4ab9-8efc-36e6f3afb169");
        File privateKeys = new File(secondDevice, "private-keys");
        if (!privateKeys.exists()) {
            privateKeys.mkdirs();
        }
        File privateKey = new File(privateKeys, "0.json");
        copyURLToFile(ContractTest.class.getResource("/second-device-private-key.json"), privateKey);
    }

    @State("User has invalid token")
    void invalidateMarysToken() throws URISyntaxException, IOException {
        tokenState = INVALID_TOKEN;
    }

    @State("Mary has uploaded document")
    void maryHasUploadedDocument() throws URISyntaxException, IOException {
        copyDirectory(new File(TEST_DATA_DIRECTORY, "uploaded-data"), getMarysDocuments());
    }

    @State(value = "Mary has uploaded document", action = TEARDOWN)
    void removeMarysUpload() throws URISyntaxException, IOException {
        File data = new File(rootPath);
        if (data.exists()) {
            deleteQuietly(data);
        }
        copyDirectory(TEST_DATA_DIRECTORY, data);
    }

    @State("Bill has uploaded document")
    void billHasUploadedDocument() throws URISyntaxException, IOException {
        copyDirectory(new File(TEST_DATA_DIRECTORY, "uploaded-data"), getBillsDocuments());
    }

    @State(value = "Bill has uploaded document", action = TEARDOWN)
    void removeBillsUpload() throws URISyntaxException, IOException {
        File data = new File(rootPath);
        if (data.exists()) {
            deleteQuietly(data);
        }
        copyDirectory(TEST_DATA_DIRECTORY, data);
    }

    @State("Mary has declined lauras invitation")
    void maryHasDeclinedLaurasInvitation() throws URISyntaxException, IOException {
        deleteQuietly(getMarysContactRequestOfLaura());
    }

    private File getAlicesData() {
        return new File(rootPath, "10ad1cce-816b-4e12-b94d-7ef824c0d162");
    }

    @State("Alice exists")
    void aliceExists() throws IOException {
        File aliceDevices = new File(getAlicesData(), "devices");
        File device = new File(aliceDevices, "1fd4f9f5-4b06-4cf3-8e86-a2e609a8e30c");
        File privateKeys = new File(device, "private-keys");
        privateKeys.mkdirs();
        writeStringToFile(new File(privateKeys, "0.json"),
            "{\"kid\":\"0\",\"encryptingDeviceId\":\"1fd4f9f5-4b06-4cf3-8e86-a2e609a8e30c\",\"key\":\""
            + "Xn3EJRWvHA+Y+2wDyoM/ICeuPIHL8T2t3KXBQBfmw3ZUt60ROTOLWU6iXwlDWRTDi/"
            + "kYXj29cY7lHE3yse6mneYSZLipfVxi5JYyi/Ocqx3bc/8fjuhKs1RnMMyvKJa2XoVf"
            + "5G02gHdOvt4Eoh13nNfEXbzbqyrXybZPxOiKw7ozyMU8+7PIHSLrPtA9cprS1Mju8a"
            + "us1FEtdD9hFXWFJ2nz8d3PhLu+sRdmRafIZNksou8hlcKxBuS+aEvQ02KXPcGP5muG"
            + "PHBYRLHbq+Ilw5RGF1Id2Z8HFdENPXijLjzy6V/zSsYrUfIxdT0p6sE=\"}",
            UTF_8);

        File publicKeys = new File(device, "public-keys");
        publicKeys.mkdirs();
        writeStringToFile(new File(publicKeys, "0.json"),
            "{\"crv\":\"P-256\",\"ext\":true,\"key_ops\":[],\"kty\":\"EC\",\"x\":\"O1aGIpmfLo"
            + "-SOJDBwBW1zyKJDUdIxpmYjg-vC8UTim4\",\"y\":\"ySJAF_0XeBWOrL-jboQvxy644ViT"
            + "d0FDgp-pSCP3ONU\"}",
            UTF_8);
    }

    @State("Alice has a chat with mary")
    void aliceHasChatWithMary() throws IOException {
        // Alice invited mary and owns the chat (ADR 0015): src/test/resources/data/<alice>/documents/
        // chat-mary holds alice's self-issued key entry and mary's invitee entry.
        writeReceivedExchange(ALICE, MARY, "chat-mary", "aW52aXRlZS13cmFwcGVkLWNoYXQta2V5LW1hcnk=", MARYS_CONTACT_INFO);

        // Message storage lives under the chat document itself (see MessageRepository.persist/
        // fetchMessages), not under a flat "messages/{contact}" folder.
        File messagesDir = new File(getAlicesData(), "documents/chat-mary/messages");
        messagesDir.mkdirs();
        File messageFile = new File(messagesDir, messageId(123) + ".json");
        writeStringToFile(messageFile,
            "{\"id\":\"" + messageId(123) + "\",\"sender\":\"" + MARY + "\",\"channel\":\"" + MARY + ":" + ALICE + "\","
            + "\"content\":\"HW8URzE9G7o/muIVmhdpPBTsmui7mlYyDmx5+d2l28tcQbJV2FXPf3e/jgZYP2Qpj70kqN7H\"}",
            UTF_8);
    }

    // ADR 0019: a group-invitation message posted into the 1:1 chat mary already has with alice -
    // exactly one message in chat-mary (unlike "Alice has a chat with mary", which also seeds
    // message 123), matching the Pact interactions verifying "a request to receive a group invitation
    // message" (a list with a single element). The invitation payload's exact ciphertext is opaque
    // to the server - a dummy body is enough, the consumer's own matchers only check its shape/type.
    @State("Mary has an invitation to alice's group in her chat with alice")
    void maryHasInvitationToAlicesGroupInChatWithAlice() throws IOException {
        writeReceivedExchange(ALICE, MARY, "chat-mary", "aW52aXRlZS13cmFwcGVkLWNoYXQta2V5LW1hcnk=", MARYS_CONTACT_INFO);

        File messagesDir = new File(getAlicesData(), "documents/chat-mary/messages");
        deleteQuietly(messagesDir);
        messagesDir.mkdirs();
        File messageFile = new File(messagesDir, messageId(902) + ".json");
        writeStringToFile(messageFile,
            "{\"id\":\"" + messageId(902) + "\",\"sender\":\"" + ALICE + "\",\"channel\":\"" + MARY + ":" + ALICE + "\","
            + "\"content\":\"AAAA\"}",
            UTF_8);
    }

    // docs/plans/share-folders.md: alice shared folders with mary - her tree holds the folders and,
    // for each, the direct-grant key entry (issuer == kid == mary) mary reads them through. The
    // content is opaque to the server; mary may read, not contribute (no contributions marker).
    // Mary shared her folder (the one of the "mary has a folder" pact fixtures) with laura: the grant
    // laura's right to contribute is bound to.
    @State("Mary has shared her folder with laura")
    void maryHasSharedHerFolderWithLaura() throws IOException {
        user = getMary();
        writeKey(MARY, "90838b2c-cea8-4d0c-85eb-9937cda788fc", LAURA, LAURA, "d3JhcHBlZC1mb2xkZXIta2V5");
    }

    @State("Alice has shared a folder with mary")
    void aliceHasSharedAFolderWithMary() throws IOException {
        user = getMary();
        for (String folderId : List.of("5a1c0000-0000-4000-8000-000000000001", "5a1c0000-0000-4000-8000-000000000003")) {
            File folder = new File(getAlicesData(), "documents/" + folderId);
            folder.mkdirs();
            // Binary like real encrypted content: the verifier detects the content type from the bytes.
            byte[] encrypted = java.util.Base64.getDecoder().decode("9rqYm7w6z5rfLM7bvp9qU1uFNQfLzcO0OPAz39BJFvLcx+1KdPuRs"
                + "+ZVQCgQHdU+B6YbHY4lHAlmLGLsx6xm9t7psn+LXqGfuNAZKhQUDG4XxWHFrMg1eB5JyKeM8GQYzysFgWo7gz1U"
                + "+Ly+2D6XSxCaFmmuBQ29zD9U0P8TO38KpXWX");
            java.nio.file.Files.write(new File(folder, "metadata.enc").toPath(), encrypted);
            writeKey(ALICE, folderId, MARY, MARY, "d3JhcHBlZC1mb2xkZXIta2V5");
        }
    }

    // Phase 2 of docs/plans/share-folders.md: alice shared a folder with mary (direct grant) and gave
    // her the right to contribute, so mary may add a document to it.
    @State("Alice has opened a folder for contributions")
    void aliceHasOpenedAFolderForContributions() throws IOException {
        user = getMary();
        File folder = new File(getAlicesData(), "documents/alices-open-folder");
        folder.mkdirs();
        byte[] encrypted = java.util.Base64.getDecoder().decode("9rqYm7w6z5rfLM7bvp9qU1uFNQfLzcO0OPAz39BJFvLcx+1KdPuRs"
            + "+ZVQCgQHdU+B6YbHY4lHAlmLGLsx6xm9t7psn+LXqGfuNAZKhQUDG4XxWHFrMg1eB5JyKeM8GQYzysFgWo7gz1U"
            + "+Ly+2D6XSxCaFmmuBQ29zD9U0P8TO38KpXWX");
        java.nio.file.Files.write(new File(folder, "metadata.enc").toPath(), encrypted);
        File rights = new File(folder, "contributions");
        rights.mkdirs();
        java.nio.file.Files.write(new File(rights, keyFileCrypto.fileName("alices-open-folder", MARY)).toPath(),
            new byte[0]);
        writeKey(ALICE, "alices-open-folder", MARY, MARY, "d3JhcHBlZC1mb2xkZXIta2V5");
    }

    @State("Alice has received a message from Mary with shared doc")
    void aRequestToReceiveMessagesWithSharedDoc() throws IOException {
        // Same ContactExchange as "Alice has a chat with mary" - written independently here since
        // pact interactions using this state don't necessarily also declare that one.
        writeReceivedExchange(ALICE, MARY, "chat-mary", "aW52aXRlZS13cmFwcGVkLWNoYXQta2V5LW1hcnk=", MARYS_CONTACT_INFO);

        File messagesDir = new File(getAlicesData(), "documents/chat-mary/messages");
        messagesDir.mkdirs();
        File messageFile = new File(messagesDir, messageId(999) + ".json");
        writeStringToFile(messageFile,
            "{\"id\":\"" + messageId(999) + "\",\"sender\":\"" + MARY + "\",\"channel\":\"" + MARY + ":" + ALICE + "\","
            + "\"content\":\"aeCDPI47cicIa11xsEcrIoJ61HTdQzttLFprdqPYP1eayYPs8/65ktZ0DxZgs6+MSOxeCpqTZGFerRWze9Az"
            + "CjaKpBJGq12foAZlbFfp56WzzAMeFg8JpT8bD/AYh6VBEa77Ipl2BLSpE5Jlszr45nDLQTzg8J3pb3EQiD8TpcndgU1Zyuc=\"}",
            UTF_8);
    }

    @State("Mary has shared a document with alice")
    void aRequestToLoadSharedKeyAsRecipient() throws IOException, URISyntaxException {
        user = new User(new UserId("10ad1cce-816b-4e12-b94d-7ef824c0d162"));
        maryHasUploadedDocument(); // ensures bb66aba3-8338-4ef4-a6f8-43ed0b39ecd3 exists
        // Alice issued this direct-grant key (issuer == kid == alice), which is what gives her the
        // "member" role on Mary's document (see RolesFilter / DocumentRepository.hasDirectGrant).
        writeKey("d20cf443-4f96-418f-a957-c8cbef8677c3", "bb66aba3-8338-4ef4-a6f8-43ed0b39ecd3",
            "10ad1cce-816b-4e12-b94d-7ef824c0d162", "10ad1cce-816b-4e12-b94d-7ef824c0d162",
            "lezn+6YMgHCKigQhu4DcXQMJiyF9z"
            + "RVNN1YdB2muAVJmAxU7AXRDfTemxSxOGiccG+ujTXE+IpyduOXVmcLvA925GR19K1HkA07"
            + "geFDdtRRzj0acDOq1nrhaTr+SSwTk0m0d/QLSeqt0CiHlwpwmD3MUOTyDHN91fumcwcyAR"
            + "3P4vmVi/3K4EcyBeKhxJnPmvxa8/bo8");
    }

    // Unlike the state above, Alice gets no direct-grant key here at all - the document exists in
    // Mary's tree, but Alice was never given a real witness for it, so a well-formed but
    // non-matching Access-Path chain (ADR 0009) is the *only* thing she can bring to the request.
    // Proves the header is actually parsed and verified server-side, not just trusted (see
    // DocumentRepository.verifyAccess / RolesFilter).
    @State("Alice has no access to Mary's uploaded document")
    void aliceHasNoAccessToMarysDocument() throws IOException, URISyntaxException {
        user = new User(new UserId(ALICE));
        maryHasUploadedDocument(); // ensures bb66aba3-8338-4ef4-a6f8-43ed0b39ecd3 exists
    }




    private Optional<Token> generateToken(HttpRequest request) {
        if (tokenState == NO_TOKEN) {
            return empty();
        }
        Optional<User> extractedUser = extractUser(request);
        long validity = tokenState == VALID_TOKEN ? ONE_DAY : -1;
        return extractedUser.map(u -> tokenService.generateAuthenticationToken(u, validity, false, sessionDevice, sessionAuthTime));
    }

    private Optional<User> extractUser(HttpRequest request) {
        if (user != null) {
            return Optional.of(user);
        }
        String path = request.getPath();
        int startIndex = "/users/".length();
        int endIndex = path.indexOf('/', startIndex + 1);
        if (endIndex < 0) {
            return Optional.of(new User(new UserId("35c34cb3-559d-4001-a67b-23259e45e69e")));
        }
        return Optional.of(new User(new UserId(path.substring(startIndex, endIndex))));
    }

    private User getMary() {
        return new User(new UserId("d20cf443-4f96-418f-a957-c8cbef8677c3"));
    }

    private File getMarysData() {
        return new File(rootPath, getMary().id().id());
    }

    private File getMarysDocuments() {
        return new File(getMarysData(), "documents");
    }

    private File getBillsData() {
        return new File(rootPath, "a358c2ed-07d4-4a25-a7db-d860d5c0b895");
    }

    private File getBillsDocuments() {
        return new File(getBillsData(), "documents");
    }

    private File getMarysContactRequestOfLaura() {
        return new File(getMarysContactRequests(), "7f53a4ea-58b7-4bbf-b94d-f2038752d5b6");
    }

    private File getMarysContactRequests() {
        return new File(getMarysData(), "contact-requests");
    }

    public enum TokenState {
        NO_TOKEN, VALID_TOKEN, INVALID_TOKEN
    }
}
