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

import static cloud.imagey.domain.token.TokenService.ONE_DAY;
import static jakarta.ws.rs.client.ClientBuilder.newClient;
import static jakarta.ws.rs.client.Entity.json;
import static org.apache.commons.io.FileUtils.copyDirectory;
import static org.apache.commons.io.FileUtils.deleteQuietly;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.util.Optional;

import jakarta.inject.Inject;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.Response;

import org.apache.meecrowave.Meecrowave;
import org.apache.meecrowave.junit5.MonoMeecrowaveConfig;
import org.apache.meecrowave.testing.ConfigurationInject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import cloud.imagey.UserFactory;
import cloud.imagey.domain.contact.ContactExchange;
import cloud.imagey.domain.contact.ContactRepository;
import cloud.imagey.domain.contact.ContactStatus;
import cloud.imagey.domain.contact.MessageContent;
import cloud.imagey.domain.contact.MessageRepository;
import cloud.imagey.domain.document.DocumentId;
import cloud.imagey.domain.document.DocumentRepository;
import cloud.imagey.domain.encryption.EncryptedContent;
import cloud.imagey.domain.encryption.EncryptedSharedKey;
import cloud.imagey.domain.encryption.EncryptedSymmetricKey;
import cloud.imagey.domain.token.Kid;
import cloud.imagey.domain.token.TokenService;
import cloud.imagey.domain.user.AccountDeletion;
import cloud.imagey.domain.user.AccountService;
import cloud.imagey.domain.user.User;
import cloud.imagey.domain.user.UserMappingService;
import cloud.imagey.domain.user.UserRepository;
import cloud.imagey.junit.GreenMail;

// ADR 0024: mary takes over a chat of laura, who is deleting her account.
@GreenMail
@MonoMeecrowaveConfig
public class AdoptionTest {

    private static final File TEST_DATA_DIRECTORY = new File("src/test/resources/data");
    private static final DocumentId CHAT = new DocumentId("chat-of-laura");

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
    private MessageRepository messageRepository;
    @Inject
    private ContactRepository contactRepository;
    @Inject
    private UserRepository userRepository;
    @Inject
    private UserMappingService userMappingService;
    @Inject
    private AccountService accountService;

    private final User mary = UserFactory.mary();
    private final User laura = UserFactory.laura();
    private final User bill = new User(UserFactory.BILL_ID);

    // The next test class shares this server: it must not find an account that is still remembered as locked.
    @AfterEach
    void forgetLockedAccounts() {
        accountService.clearCache();
    }

    @BeforeEach
    void initializeState() throws IOException {
        File data = new File(rootPath);
        deleteQuietly(data);
        copyDirectory(TEST_DATA_DIRECTORY, data);
        deleteQuietly(new File(data, mary.id().id() + "/contact-requests"));
        deleteQuietly(new File(data, laura.id().id() + "/contact-requests"));
        accountService.clearCache();
        // laura invited mary and owns the chat, which has a message of mary
        contactRepository.persist(new ContactExchange(laura, mary, ContactStatus.RECEIVED, null,
            CHAT, null, null, null));
        documentRepository.persist(laura, CHAT, new EncryptedContent("chat".getBytes()));
        documentRepository.create(laura, CHAT,
            new EncryptedSharedKey(mary, new Kid(mary.id().id()), new EncryptedSymmetricKey("d3JhcHBlZA==")));
        messageRepository.persist(laura, CHAT, mary, new MessageContent("hello"));
    }

    @Test
    @DisplayName("A contact takes over the chat of an account that is leaving, with everything in it")
    void adoptsChat() {
        leave(laura);

        Response adopted = adopt(mary, CHAT, laura);

        assertThat(adopted.getStatus()).isEqualTo(200);
        assertThat(documentRepository.documentExists(mary, CHAT)).isTrue();
        assertThat(documentRepository.documentExists(laura, CHAT)).isFalse();
        assertThat(messageRepository.fetchMessages(mary, CHAT, Optional.empty())).hasSize(1);
        assertThat(messageRepository.fetchMessages(laura, CHAT, Optional.empty())).isEmpty();
        assertThat(documentRepository.hasDirectGrant(mary, CHAT, mary)).isTrue();
        assertThat(documentRepository.findMovedTo(laura, CHAT)).contains(mary);
        // the old place says where it went
        Response old = get(laura, "documents/" + CHAT.id(), mary);
        assertThat(old.getStatus()).isEqualTo(410);
        assertThat(old.getHeaderString("Location")).endsWith("/users/" + mary.id().id() + "/documents/chat-of-laura");
        assertThat(get(mary, "documents/" + CHAT.id(), mary).getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("A second adoption is told who was first")
    void secondAdoptionConflicts() {
        leave(laura);
        adopt(mary, CHAT, laura);

        Response second = adopt(mary, CHAT, laura);

        assertThat(second.getStatus()).isEqualTo(409);
        assertThat(second.readEntity(String.class)).contains(mary.id().id());
    }

    @Test
    @DisplayName("Only a contact who reaches the document may adopt it, and only from an account that is leaving")
    void adoptionRules() {
        assertThat(adopt(mary, CHAT, laura).getStatus()).isEqualTo(403);

        leave(laura);
        assertThat(adopt(bill, CHAT, laura).getStatus()).isEqualTo(403);
        assertThat(adopt(mary, new DocumentId("unknown"), laura).getStatus()).isEqualTo(403);

        documentRepository.persist(mary, CHAT, new EncryptedContent("mine".getBytes()));
        assertThat(adopt(mary, CHAT, laura).getStatus()).isEqualTo(409);
        assertThat(documentRepository.documentExists(laura, CHAT)).isTrue();
    }

    @Test
    @DisplayName("Every read in the tree of a leaving account says so, reads in other trees do not")
    void noticeOnReads() {
        leave(laura);

        Response leaving = get(laura, "status", mary);
        Response other = get(mary, "status", mary);

        assertThat(leaving.getHeaderString("Account-Deletion")).isNotNull();
        assertThat(other.getHeaderString("Account-Deletion")).isNull();
        assertThat(newClient().target("http://localhost:" + config.getHttpPort())
            .path("users").path(laura.id().id()).path("status").request().get().getHeaderString("Account-Deletion"))
            .isNull();
    }

    @Test
    @DisplayName("A document that is missing in a leaving account is not found")
    void missingDocument() {
        leave(laura);
        documentRepository.move(laura, CHAT, bill);
        deleteQuietly(new File(rootPath, laura.id().id() + "/documents/" + CHAT.id() + "/moved-to.json"));

        assertThat(adopt(mary, CHAT, laura).getStatus()).isEqualTo(403);
    }

    @Test
    @DisplayName("A leaving account can still ask for a new login, which is how it cancels the deletion")
    void leavingAccountCanSignInAgain() {
        leave(mary);

        Response response = newClient().target("http://localhost:" + config.getHttpPort())
            .path("users").path("verifications").request().cookie(session(mary))
            .post(json("{\"email\":\"mary@imagey.cloud\"}"));

        assertThat(response.getStatus()).isNotEqualTo(423);
    }

    private void leave(User user) {
        Instant now = Instant.now();
        String key = userMappingService.findIndexKey(
            user.equals(laura) ? UserFactory.LAURA_EMAIL : UserFactory.MARY_EMAIL, user).orElseThrow();
        userRepository.scheduleDeletion(user, new AccountDeletion(now, now.plusSeconds(3600), key, false));
        accountService.clearCache();
    }

    private Response adopt(User caller, DocumentId document, User from) {
        return newClient().target("http://localhost:" + config.getHttpPort())
            .path("users").path(caller.id().id()).path("documents").path(document.id()).path("adoption")
            .request().cookie(session(caller))
            .post(json("{\"from\":\"" + from.id().id() + "\"}"));
    }

    private Response get(User owner, String path, User caller) {
        var target = newClient().target("http://localhost:" + config.getHttpPort()).path("users").path(owner.id().id());
        for (String segment : path.split("/")) {
            target = target.path(segment);
        }
        return target.request().cookie(session(caller)).get();
    }

    private Cookie session(User user) {
        return new Cookie("token", tokenService
            .generateAuthenticationToken(user, ONE_DAY, false, Optional.empty(), Optional.empty()).token());
    }
}
