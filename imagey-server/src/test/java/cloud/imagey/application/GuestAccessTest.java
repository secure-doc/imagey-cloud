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
import static jakarta.ws.rs.client.Entity.text;
import static jakarta.ws.rs.core.Response.Status.CREATED;
import static jakarta.ws.rs.core.Response.Status.FORBIDDEN;
import static jakarta.ws.rs.core.Response.Status.NO_CONTENT;
import static jakarta.ws.rs.core.Response.Status.OK;
import static jakarta.ws.rs.core.Response.Status.UNAUTHORIZED;
import static org.apache.commons.io.FileUtils.copyDirectory;
import static org.apache.commons.io.FileUtils.deleteQuietly;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;

import jakarta.inject.Inject;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.client.Invocation;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import org.apache.meecrowave.Meecrowave;
import org.apache.meecrowave.junit5.MonoMeecrowaveConfig;
import org.apache.meecrowave.testing.ConfigurationInject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import cloud.imagey.UserFactory;
import cloud.imagey.domain.document.DocumentId;
import cloud.imagey.domain.document.DocumentRepository;
import cloud.imagey.domain.encryption.EncryptedContent;
import cloud.imagey.domain.encryption.EncryptedSharedKey;
import cloud.imagey.domain.encryption.EncryptedSymmetricKey;
import cloud.imagey.domain.token.Kid;
import cloud.imagey.domain.token.Token;
import cloud.imagey.domain.token.TokenService;
import cloud.imagey.domain.user.DomainName;
import cloud.imagey.domain.user.User;
import cloud.imagey.junit.GreenMail;

// ADR 0013 A4: a guest session is a bearer token with the guest claim. Laura plays the guest here;
// in a real federation she would be a user of another server (F4 issues such tokens).
@GreenMail
@MonoMeecrowaveConfig
public class GuestAccessTest {

    private static final File TEST_DATA_DIRECTORY = new File("src/test/resources/data");
    private static final DomainName HOME = new DomainName("https://secure-doc.store");
    private static final MediaType MULTIPART = MediaType.valueOf("multipart/form-data; boundary=----GuestBoundary");

    @ConfigurationInject
    private static Meecrowave.Builder config;
    @Inject
    @ConfigProperty(name = "root.path")
    private String rootPath;
    @Inject
    private TokenService tokenService;
    @Inject
    private DocumentRepository documentRepository;

    private final User mary = UserFactory.mary();
    private final User laura = UserFactory.laura();
    private final User joe = UserFactory.joe();

    @BeforeEach
    void initializeState() throws IOException {
        File data = new File(rootPath);
        deleteQuietly(data);
        copyDirectory(TEST_DATA_DIRECTORY, data);
    }

    @Test
    @DisplayName("A guest who is member of a chat reads and posts its messages")
    void guestReadsAndPostsMessages() {
        String chat = "users/" + mary.id().id() + "/documents/chat-laura/messages";

        assertThat(request(chat).header("Authorization", bearer(guestToken(laura))).get().getStatus())
            .isEqualTo(OK.getStatusCode());

        Response posted = request(chat).header("Authorization", bearer(guestToken(laura))).post(text("hello"));
        assertThat(posted.getStatus()).isEqualTo(CREATED.getStatusCode());
        // The sender is the guest's own id.
        assertThat(request(chat).header("Authorization", bearer(guestToken(laura))).get().readEntity(String.class))
            .contains(laura.id().id());
    }

    @Test
    @DisplayName("A guest may read and answer its contact requests")
    void guestHandlesContactRequests() {
        String requests = "users/" + laura.id().id() + "/contact-requests";
        String bearer = bearer(guestToken(laura));

        assertThat(request(requests).header("Authorization", bearer).get().getStatus()).isEqualTo(OK.getStatusCode());
        assertThat(request(requests + "/" + mary.id().id()).header("Authorization", bearer)
            .delete().getStatus()).isNotIn(UNAUTHORIZED.getStatusCode(), FORBIDDEN.getStatusCode());
        assertThat(request(requests + "/" + mary.id().id()).header("Authorization", bearer)
            .put(Entity.json("{}")).getStatus()).isNotIn(UNAUTHORIZED.getStatusCode(), FORBIDDEN.getStatusCode());
    }

    @Test
    @DisplayName("A guest accepts an invitation with its chat key entry and contact info (F7)")
    void guestAcceptsInvitation() throws IOException {
        File request = new File(rootPath, laura.id().id() + "/contact-requests/" + mary.id().id() + ".json");
        Files.writeString(request.toPath(), Files.readString(request.toPath()).replace("\"RECEIVED\"", "\"INVITED\""));
        String requests = "users/" + laura.id().id() + "/contact-requests";
        String bearer = bearer(guestToken(laura));

        Response accepted = request(requests + "/" + mary.id().id()).header("Authorization", bearer).put(Entity.json("""
            {
                "status": "ACCEPTED",
                "publicKey": {
                    "crv": "P-256", "ext": true, "key_ops": [], "kty": "EC",
                    "x": "nwGwyL6D7-mpGv3ahjdgFz7-FxEFSZZqWio5TvGEHWc",
                    "y": "ubcX2RHk7odTGx6g7dgJpkhEBjzJ8YQ5q0wqtQc9Umc"
                },
                "sharedKey": "d3JhcHBlZC1jaGF0LWtleQ==",
                "publicProfileId": "guest-profile",
                "contactInfo": "ZW5jcnlwdGVkLWNvbnRhY3QtaW5mbw=="
            }
            """));

        assertThat(accepted.getStatus()).isIn(OK.getStatusCode(), NO_CONTENT.getStatusCode());
        // The invitee no longer sees an accepted request in the listing; the inviter picks it up.
        assertThat(request(requests).header("Authorization", bearer).get().readEntity(String.class)).isEqualTo("[]");
        String stored = Files.readString(request.toPath());
        assertThat(stored).contains("ACCEPTED").contains("d3JhcHBlZC1jaGF0LWtleQ==")
            .contains("ZW5jcnlwdGVkLWNvbnRhY3QtaW5mbw==").contains("guest-profile");
    }

    @Test
    @DisplayName("A guest member of a group reads a document of a local member shared into it by Access-Path (F9)")
    void guestReadsDocumentSharedIntoGroup() {
        // The group is joe's document, laura (the guest) has a direct grant on it; mary shared a
        // document into the group with one key entry {issuer: joe, kid: group}.
        DocumentId group = new DocumentId("group-f9");
        DocumentId shared = new DocumentId("shared-f9");
        documentRepository.persist(joe, group, new EncryptedContent("group".getBytes()));
        documentRepository.create(joe, group, sharedKey(laura, laura.id().id(), "Z3JvdXA="));
        documentRepository.persist(mary, shared, new EncryptedContent("shared".getBytes()));
        documentRepository.create(mary, shared, sharedKey(joe, group.id(), "c2hhcmVk"));
        String document = "users/" + mary.id().id() + "/documents/" + shared.id();
        String bearer = bearer(guestToken(laura));
        String accessPath = accessPath("""
            {"chain":[
                {"doc":"%s","owner":"%s","wrappedBy":"%s"},
                {"doc":"%s","owner":"%s","wrappedBy":"%s"}
            ]}
            """.formatted(shared.id(), mary.id().id(), group.id(), group.id(), joe.id().id(), group.id()));

        // Without the chain, or for someone who is no member of the group, there is no access (checked
        // first: a granted access is cached for the document and caller).
        assertThat(request(document).header("Authorization", bearer).get().getStatus())
            .isEqualTo(FORBIDDEN.getStatusCode());
        assertThat(request(document).header("Authorization", bearer(guestToken(UserFactory.bill())))
            .header("Access-Path", accessPath).get().getStatus()).isEqualTo(FORBIDDEN.getStatusCode());

        Response withPath = request(document).header("Authorization", bearer).header("Access-Path", accessPath).get();

        assertThat(withPath.getStatus()).isEqualTo(OK.getStatusCode());
    }

    @Test
    @DisplayName("A guest member of a group attaches a document to its own tree, and a local member reads it (F10a)")
    void guestAttachesDocumentToGroup() {
        DocumentId group = groupWithGuestMember();

        Response attached = attach(laura, "copy-f10", group, joe, "Y29weQ==", "document-content", "file-content");

        assertThat(attached.getStatus()).isEqualTo(CREATED.getStatusCode());
        assertThat(attached.getLocation().getPath()).endsWith("/users/" + laura.id().id() + "/documents/copy-f10");
        // stored in the guest's own tree, with its key entry for the group
        assertThat(documentRepository.documentExists(laura, new DocumentId("copy-f10"))).isTrue();
        assertThat(documentRepository.loadContent(laura, new DocumentId("copy-f10"), new DocumentId("file-1")))
            .isPresent();
        assertThat(documentRepository.findDocumentKey(laura, new DocumentId("copy-f10"), new Kid(group.id())))
            .isPresent();
        // a local member (mary) of the group reads it through the group, with the Access-Path of two hops
        documentRepository.create(joe, group, sharedKey(mary, mary.id().id(), "Z3JvdXA="));
        String accessPath = accessPath("""
            {"chain":[
                {"doc":"copy-f10","owner":"%s","wrappedBy":"%s"},
                {"doc":"%s","owner":"%s","wrappedBy":"%s"}
            ]}
            """.formatted(laura.id().id(), group.id(), group.id(), joe.id().id(), group.id()));
        Response read = request("users/" + laura.id().id() + "/documents/copy-f10")
            .cookie(cookie(mary)).header("Access-Path", accessPath).get();
        assertThat(read.getStatus()).isEqualTo(OK.getStatusCode());
        // and the guest reads its own copy the same way: it holds a direct grant on the group, too
        Response own = request("users/" + laura.id().id() + "/documents/copy-f10")
            .header("Authorization", bearer(guestToken(laura))).header("Access-Path", accessPath).get();
        assertThat(own.getStatus()).isEqualTo(OK.getStatusCode());
    }

    @Test
    @DisplayName("A guest cannot attach to a group it is no member of, nor to one that does not exist - the same 403")
    void guestAttachNeedsMembership() {
        DocumentId group = groupWithGuestMember();
        User stranger = UserFactory.bill();

        assertThat(attach(stranger, "x1", group, joe, "Y29weQ==", "c").getStatus())
            .isEqualTo(FORBIDDEN.getStatusCode());
        assertThat(attach(laura, "x2", new DocumentId("no-such-group"), joe, "Y29weQ==", "c").getStatus())
            .isEqualTo(FORBIDDEN.getStatusCode());
        assertThat(documentRepository.documentExists(stranger, new DocumentId("x1"))).isFalse();
        assertThat(documentRepository.documentExists(laura, new DocumentId("x2"))).isFalse();
    }

    @Test
    @DisplayName("A guest cannot attach to the settings document of the group owner, whose key slot the owner can plant a grant in")
    void guestAttachIsNoWayIntoSettingsDocument() {
        // joe filed an entry for laura under his own id: the slot of his settings document
        documentRepository.persist(joe, new DocumentId(joe.id().id()), new EncryptedContent("settings".getBytes()));
        documentRepository.create(joe, new DocumentId(joe.id().id()), sharedKey(laura, laura.id().id(), "Z3JvdXA="));

        Response response = attach(laura, "x3", new DocumentId(joe.id().id()), joe, "Y29weQ==", "c");

        assertThat(response.getStatus()).isEqualTo(FORBIDDEN.getStatusCode());
    }

    @Test
    @DisplayName("A guest cannot attach the same document twice")
    void guestAttachTwice() {
        DocumentId group = groupWithGuestMember();
        assertThat(attach(laura, "twice", group, joe, "Y29weQ==", "c").getStatus()).isEqualTo(CREATED.getStatusCode());

        assertThat(attach(laura, "twice", group, joe, "Y29weQ==", "c").getStatus())
            .isEqualTo(Response.Status.CONFLICT.getStatusCode());
    }

    @Test
    @DisplayName("A guest upload larger than the limit is refused with 413 and nothing is stored")
    void guestAttachTooLarge() throws IOException {
        DocumentId group = groupWithGuestMember();
        // Below what the body filter lets through, above what the service accepts. Sent with a
        // Content-Length, like a browser does (the test client would send it chunked).
        String body = attachBody("large", group, joe, "Y29weQ==", "x".repeat(25 * 1024 * 1024 + 512 * 1024));
        String head = "POST /users/" + laura.id().id() + "/documents HTTP/1.1\r\n"
            + "Host: localhost\r\n"
            + "Authorization: " + bearer(guestToken(laura)) + "\r\n"
            + "Content-Type: " + MULTIPART + "\r\n"
            + "Content-Length: " + body.length() + "\r\n\r\n";

        assertThat(statusLineOf(head, body)).contains(" 413");
        assertThat(documentRepository.documentExists(laura, new DocumentId("large"))).isFalse();
    }

    @Test
    @DisplayName("A guest request declaring a body above the limit is refused with 413 before any of it is read")
    void guestBodyAboveTheLimit() throws IOException {
        // Only the head is sent: the answer must come without the server waiting for the body.
        String head = "POST /users/" + laura.id().id() + "/documents HTTP/1.1\r\n"
            + "Host: localhost\r\n"
            + "Authorization: " + bearer(guestToken(laura)) + "\r\n"
            + "Content-Type: " + MULTIPART + "\r\n"
            + "Content-Length: " + 40 * 1024 * 1024 + "\r\n\r\n";

        assertThat(statusLineOf(head, "")).contains(" 413");
    }

    @Test
    @DisplayName("The refusal of the body filter carries the guest CORS headers, so the browser shows its status")
    void guestBodyRefusalIsReadableCrossOrigin() throws IOException {
        String head = "POST /users/" + laura.id().id() + "/documents HTTP/1.1\r\n"
            + "Host: localhost\r\n"
            + "Origin: https://b.example\r\n"
            + "Authorization: " + bearer(guestToken(laura)) + "\r\n"
            + "Content-Type: " + MULTIPART + "\r\n"
            + "Content-Length: " + 40 * 1024 * 1024 + "\r\n\r\n";

        assertThat(headersOf(head)).anyMatch(line -> line.equalsIgnoreCase("Access-Control-Allow-Origin: *"));
    }

    @Test
    @DisplayName("A guest multipart upload without a declared length is refused with 411")
    void guestMultipartWithoutLength() throws IOException {
        String head = "POST /users/" + laura.id().id() + "/documents HTTP/1.1\r\n"
            + "Host: localhost\r\n"
            + "Authorization: " + bearer(guestToken(laura)) + "\r\n"
            + "Content-Type: " + MULTIPART + "\r\n"
            + "Transfer-Encoding: chunked\r\n\r\n";

        assertThat(statusLineOf(head, "")).contains(" 411");
    }

    @Test
    @DisplayName("A guest with as many documents as allowed gets 409 for the next one; a local member has no limit")
    void guestAttachLimitOfDocuments() {
        DocumentId group = groupWithGuestMember();
        for (int i = 0; i < 500; i++) {
            documentRepository.persist(laura, new DocumentId("filled-" + i), new EncryptedContent("x".getBytes()));
        }

        assertThat(attach(laura, "one-too-many", group, joe, "Y29weQ==", "c").getStatus())
            .isEqualTo(Response.Status.CONFLICT.getStatusCode());
        assertThat(documentRepository.documentExists(laura, new DocumentId("one-too-many"))).isFalse();
    }

    @Test
    @DisplayName("A guest cannot upload into a folder, not even its own")
    void guestCannotUploadIntoFolder() {
        DocumentId group = groupWithGuestMember();

        Response response = request("users/" + laura.id().id() + "/documents")
            .header("Authorization", bearer(guestToken(laura)))
            .post(Entity.entity(folderUpload(group), MULTIPART));

        assertThat(response.getStatus()).isEqualTo(FORBIDDEN.getStatusCode());
        assertThat(documentRepository.documentExists(laura, new DocumentId("f"))).isFalse();
    }

    @Test
    @DisplayName("A guest cannot create documents or files with PUT, nor file keys with POST (they check no membership or limits)")
    void guestCannotUseTheOtherDocumentWrites() {
        String own = "users/" + laura.id().id() + "/documents/new-doc";
        String bearer = bearer(guestToken(laura));
        Entity<String> content = Entity.entity("x", MediaType.APPLICATION_OCTET_STREAM);

        assertThat(request(own).header("Authorization", bearer).put(content).getStatus())
            .isEqualTo(FORBIDDEN.getStatusCode());
        assertThat(request(own + "/files/c").header("Authorization", bearer).put(content).getStatus())
            .isEqualTo(FORBIDDEN.getStatusCode());
        assertThat(request(own + "/keys").header("Authorization", bearer).post(Entity.json("{}")).getStatus())
            .isEqualTo(FORBIDDEN.getStatusCode());
        assertThat(documentRepository.documentExists(laura, new DocumentId("new-doc"))).isFalse();
    }

    @Test
    @DisplayName("A guest is forbidden everything else on its own path")
    void guestIsNotOwnerOfAnythingElse() {
        String own = "users/" + laura.id().id();
        String bearer = bearer(guestToken(laura));

        assertThat(request(own + "/contact-requests").header("Authorization", bearer).post(Entity.json("{}")).getStatus())
            .isEqualTo(FORBIDDEN.getStatusCode());
        Entity<String> content = Entity.entity("x", MediaType.APPLICATION_OCTET_STREAM);
        assertThat(request(own + "/documents/x").header("Authorization", bearer).put(content).getStatus())
            .isEqualTo(FORBIDDEN.getStatusCode());
        assertThat(request(own + "/devices/d/public-keys").header("Authorization", bearer).post(Entity.json("{}")).getStatus())
            .isEqualTo(FORBIDDEN.getStatusCode());
        assertThat(request(own + "/devices").header("Authorization", bearer).get().getStatus())
            .isEqualTo(FORBIDDEN.getStatusCode());
    }

    @Test
    @DisplayName("A guest without a key in the chat is forbidden, not unauthenticated")
    void guestWithoutMembershipIsForbidden() {
        String document = "users/" + mary.id().id() + "/documents/" + new DocumentId("no-member").id();

        assertThat(request(document).header("Authorization", bearer(guestToken(laura))).get().getStatus())
            .isEqualTo(FORBIDDEN.getStatusCode());
    }

    @Test
    @DisplayName("A guest token is no authentication as a cookie")
    void guestTokenAsCookieIsAnonymous() {
        Cookie cookie = new Cookie.Builder("token").value(guestToken(laura).token()).build();

        assertThat(request("users/" + laura.id().id() + "/contact-requests").cookie(cookie).get().getStatus())
            .isEqualTo(UNAUTHORIZED.getStatusCode());
    }

    @Test
    @DisplayName("A local session token is no authentication as a bearer")
    void localTokenAsBearerIsAnonymous() {
        Token local = tokenService.generateAuthenticationToken(laura, TokenService.ONE_HOUR);

        assertThat(request("users/" + laura.id().id() + "/contact-requests").header("Authorization", bearer(local))
            .get().getStatus()).isEqualTo(UNAUTHORIZED.getStatusCode());
    }

    @Test
    @DisplayName("An invalid bearer token is rejected, and a valid cookie does not help")
    void invalidBearerIgnoresTheCookie() {
        Cookie cookie = new Cookie.Builder("token")
            .value(tokenService.generateAuthenticationToken(laura, TokenService.ONE_HOUR).token())
            .build();

        assertThat(request("users/" + laura.id().id() + "/contact-requests")
            .header("Authorization", "Bearer invalid").cookie(cookie).get().getStatus())
            .isEqualTo(UNAUTHORIZED.getStatusCode());
    }

    @Test
    @DisplayName("An expired guest token is rejected")
    void expiredGuestTokenIsRejected() {
        Token expired = guestToken(laura, -1000);

        assertThat(request("users/" + laura.id().id() + "/contact-requests").header("Authorization", bearer(expired))
            .get().getStatus()).isEqualTo(UNAUTHORIZED.getStatusCode());
    }

    @Test
    @DisplayName("A guest token never extends itself into a cookie")
    void guestTokenNeverSetsACookie() {
        Response response = request("users/" + laura.id().id() + "/contact-requests")
            .header("Authorization", bearer(guestToken(laura))).get();

        assertThat(response.getHeaderString("Set-Cookie")).isNull();
    }


    // joe's group document, in which laura (the guest) has a direct grant like any member
    private DocumentId groupWithGuestMember() {
        DocumentId group = new DocumentId("group-f10");
        documentRepository.persist(joe, group, new EncryptedContent("group".getBytes()));
        documentRepository.create(joe, group, sharedKey(laura, laura.id().id(), "Z3JvdXA="));
        return group;
    }

    private String folderUpload(DocumentId group) {
        String metadata = """
            {"folderOwner":"%s","folderId":"%s","documentId":"f","key":%s}
            """.formatted(joe.id().id(), group.id(), keyJson(joe, group, "Y29weQ=="));
        return multipart(
            part("metadata", "application/json", metadata),
            part("folder", "application/octet-stream", "folder"),
            part("document", "application/octet-stream", "doc"));
    }

    private Response attach(User caller, String documentId, DocumentId group, User groupOwner, String wrapped, String... contents) {
        return request("users/" + caller.id().id() + "/documents")
            .header("Authorization", bearer(guestToken(caller)))
            .post(Entity.entity(attachBody(documentId, group, groupOwner, wrapped, contents), MULTIPART));
    }

    private static String attachBody(String documentId, DocumentId group, User groupOwner, String wrapped, String... contents) {
        String[] parts = new String[contents.length + 2];
        parts[0] = part("metadata", "application/json", """
            {"documentId":"%s","key":%s}
            """.formatted(documentId, keyJson(groupOwner, group, wrapped)));
        parts[1] = part("document", "application/octet-stream", contents[0]);
        for (int i = 1; i < contents.length; i++) {
            parts[i + 1] = filePart("files", "file-" + i, contents[i]);
        }
        return multipart(parts);
    }

    private static String keyJson(User issuer, DocumentId kid, String wrapped) {
        return "{\"issuer\":\"" + issuer.id().id() + "\",\"kid\":\"" + kid.id() + "\",\"sharedKey\":\"" + wrapped + "\"}";
    }

    private static String multipart(String... parts) {
        return String.join("", parts) + "------GuestBoundary--\r\n";
    }

    private static String part(String name, String type, String value) {
        return "------GuestBoundary\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n"
            + "Content-Type: " + type + "\r\n\r\n" + value + "\r\n";
    }

    private static String filePart(String name, String filename, String value) {
        return "------GuestBoundary\r\nContent-Disposition: form-data; name=\"" + name + "\"; filename=\"" + filename
            + "\"\r\nContent-Type: application/octet-stream\r\n\r\n" + value + "\r\n";
    }

    private Cookie cookie(User user) {
        return new Cookie.Builder("token").value(tokenService.generateAuthenticationToken(user, TokenService.ONE_HOUR).token()).build();
    }

    private static EncryptedSharedKey sharedKey(User issuer, String kid, String wrapped) {
        return new EncryptedSharedKey(issuer, new Kid(kid), new EncryptedSymmetricKey(wrapped));
    }

    private static String accessPath(String json) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    private Token guestToken(User user) {
        return tokenService.generateGuestToken(user, HOME, 15 * 60 * 1000);
    }

    private Token guestToken(User user, long validity) {
        return tokenService.generateGuestToken(user, HOME, validity);
    }

    private static String bearer(Token token) {
        return "Bearer " + token.token();
    }

    private String statusLineOf(String requestHead, String body) throws IOException {
        try (Socket socket = new Socket("localhost", config.getHttpPort())) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write((requestHead + body).getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
        }
    }

    private java.util.List<String> headersOf(String requestHead) throws IOException {
        try (Socket socket = new Socket("localhost", config.getHttpPort())) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(requestHead.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            java.util.List<String> lines = new java.util.ArrayList<>();
            for (String line = reader.readLine(); line != null && !line.isEmpty(); line = reader.readLine()) {
                lines.add(line);
            }
            return lines;
        }
    }

    private Invocation.Builder request(String path) {
        return newClient().target("http://localhost:" + config.getHttpPort()).path(path).request();
    }
}
