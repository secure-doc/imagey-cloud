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
import static jakarta.ws.rs.client.Entity.json;
import static jakarta.ws.rs.core.MediaType.APPLICATION_OCTET_STREAM;
import static java.util.UUID.randomUUID;
import static org.apache.commons.io.FileUtils.forceDelete;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;

import jakarta.inject.Inject;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.Response;

import org.apache.meecrowave.Meecrowave;
import org.apache.meecrowave.junit5.MonoMeecrowaveConfig;
import org.apache.meecrowave.testing.ConfigurationInject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import cloud.imagey.domain.document.DocumentId;
import cloud.imagey.domain.document.DocumentRepository;
import cloud.imagey.domain.encryption.EncryptedContent;
import cloud.imagey.domain.token.TokenService;
import cloud.imagey.domain.user.User;
import cloud.imagey.domain.user.UserId;
import cloud.imagey.junit.GreenMail;

// Covers the metadata GET/PUT of DocumentResource. The multipart upload contract lives in
// DocumentUploadTest.
@GreenMail
@MonoMeecrowaveConfig
public class DocumentResourceTest {

    private static final String OWNER_ID = "00000001-0000-4000-8000-000000000001";

    @ConfigurationInject
    private static Meecrowave.Builder config;
    @Inject
    @ConfigProperty(name = "root.path")
    private String rootPath;
    @Inject
    private TokenService tokenService;
    @Inject
    private DocumentRepository documentRepository;

    private Cookie userCookie;
    private User user;

    @BeforeEach
    void initializeState() throws URISyntaxException, IOException {
        File data = new File(rootPath);
        if (data.exists()) {
            forceDelete(data);
        }
        data.mkdirs();

        user = new User(new UserId(OWNER_ID));
        userCookie = new Cookie.Builder("token").value(tokenService.generateAuthenticationToken(user, Integer.MAX_VALUE).token()).build();
    }

    @Test
    @DisplayName("Metadata can be updated")
    void updateMetadata() {
        DocumentId documentId = givenDocument();

        Response response = document(documentId)
            .put(entity(new byte[]{1, 2, 3}, APPLICATION_OCTET_STREAM));

        assertThat(response.getStatusInfo().toEnum()).isEqualTo(Response.Status.NO_CONTENT);
    }

    @Test
    @DisplayName("Metadata can be updated with the current ETag, and again with the returned one")
    void updateMetadataWithCurrentEtag() {
        DocumentId documentId = givenDocument();
        String etag = documentRepository.getETag(user, documentId).orElseThrow();

        Response first = document(documentId).header("If-Match", "\"" + etag + "\"")
            .put(entity(new byte[]{1, 2, 3}, APPLICATION_OCTET_STREAM));
        Response second = document(documentId).header("If-Match", first.getHeaderString("ETag"))
            .put(entity(new byte[]{4, 5, 6}, APPLICATION_OCTET_STREAM));

        assertThat(first.getStatusInfo().toEnum()).isEqualTo(Response.Status.NO_CONTENT);
        assertThat(second.getStatusInfo().toEnum()).isEqualTo(Response.Status.NO_CONTENT);
        assertThat(documentRepository.loadEncryptedMetadata(user, documentId).orElseThrow().content())
            .isEqualTo(new byte[]{4, 5, 6});
    }

    @Test
    @DisplayName("Metadata update fails with wrong ETag")
    void updateMetadataWrongEtag() {
        DocumentId documentId = givenDocument();

        Response response = document(documentId)
            .header("If-Match", "\"wrong\"")
            .put(entity(new byte[]{1, 2, 3}, APPLICATION_OCTET_STREAM));

        assertThat(response.getStatusInfo().toEnum()).isEqualTo(Response.Status.PRECONDITION_FAILED);
    }

    @Test
    @DisplayName("PUT on a documentId that does not exist yet creates it")
    void updateMetadataCreatesMissingDocument() {
        DocumentId documentId = new DocumentId(randomUUID().toString());

        Response response = document(documentId)
            .put(entity(new byte[]{1, 2, 3}, APPLICATION_OCTET_STREAM));

        assertThat(response.getStatusInfo().toEnum()).isEqualTo(Response.Status.NO_CONTENT);
        assertThat(documentRepository.loadEncryptedMetadata(user, documentId).orElseThrow().content())
            .isEqualTo(new byte[]{1, 2, 3});
    }

    @Test
    @DisplayName("PUT with If-Match on a missing document fails, because it does not have the expected version")
    void updateMissingDocumentWithEtag() {
        DocumentId documentId = new DocumentId(randomUUID().toString());

        Response response = document(documentId).header("If-Match", "\"some-tag\"")
            .put(entity(new byte[]{1, 2, 3}, APPLICATION_OCTET_STREAM));

        assertThat(response.getStatusInfo().toEnum()).isEqualTo(Response.Status.PRECONDITION_FAILED);
        assertThat(documentRepository.documentExists(user, documentId)).isFalse();
    }

    @Test
    @DisplayName("PUT returns the ETag of the stored metadata")
    void updateMetadataReturnsEtag() {
        DocumentId existing = givenDocument();
        DocumentId created = new DocumentId(randomUUID().toString());

        for (DocumentId documentId: new DocumentId[] {existing, created}) {
            Response response = document(documentId).put(entity(new byte[]{1, 2, 3}, APPLICATION_OCTET_STREAM));

            assertThat(response.getEntityTag().getValue())
                .isEqualTo(documentRepository.getETag(user, documentId).orElseThrow());
        }
    }

    @Test
    @DisplayName("PUT without content is rejected and keeps the metadata")
    void updateMetadataWithoutContent() {
        DocumentId documentId = givenDocument();

        Response response = document(documentId).put(entity(new byte[0], APPLICATION_OCTET_STREAM));

        assertThat(response.getStatusInfo().toEnum()).isEqualTo(Response.Status.BAD_REQUEST);
        assertThat(documentRepository.loadEncryptedMetadata(user, documentId).orElseThrow().content())
            .isEqualTo("metadata".getBytes());
    }

    @Test
    @DisplayName("A shared key without issuer, kid or key is rejected with 400")
    void storeIncompleteSharedKey() {
        DocumentId documentId = givenDocument();

        for (String key: new String[] {
            "{\"kid\":\"k\",\"sharedKey\":\"AAAA\"}",
            "{\"issuer\":\"i\",\"sharedKey\":\"AAAA\"}",
            "{\"issuer\":\"i\",\"kid\":\"k\"}"}) {

            assertThat(request(documentId.id() + "/keys").post(json(key)).getStatusInfo().toEnum())
                .as(key).isEqualTo(Response.Status.BAD_REQUEST);
        }
    }

    @Test
    @DisplayName("Keys and files of a missing document are rejected with 404 and not stored")
    void storeKeyAndFileOfMissingDocument() {
        String documentId = randomUUID().toString();

        Response key = request(documentId + "/keys")
            .post(json("{\"issuer\":\"i\",\"kid\":\"k\",\"sharedKey\":\"AAAA\"}"));
        Response file = request(documentId + "/files/" + randomUUID())
            .put(entity(new byte[]{1, 2, 3}, APPLICATION_OCTET_STREAM));

        assertThat(key.getStatusInfo().toEnum()).isEqualTo(Response.Status.NOT_FOUND);
        assertThat(file.getStatusInfo().toEnum()).isEqualTo(Response.Status.NOT_FOUND);
        assertThat(new File(rootPath, user.id().id() + "/documents/" + documentId)).doesNotExist();
    }

    private DocumentId givenDocument() {
        DocumentId documentId = new DocumentId(randomUUID().toString());
        documentRepository.persist(user, documentId, new EncryptedContent("metadata".getBytes()));
        return documentId;
    }

    private jakarta.ws.rs.client.Invocation.Builder document(DocumentId documentId) {
        return request(documentId.id());
    }

    private jakarta.ws.rs.client.Invocation.Builder request(String path) {
        return newClient().target("http://localhost:" + config.getHttpPort())
            .path("users").path(user.id().id()).path("documents").path(path)
            .request()
            .cookie(userCookie);
    }
}
