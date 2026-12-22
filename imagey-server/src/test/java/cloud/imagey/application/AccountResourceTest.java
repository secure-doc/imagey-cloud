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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import jakarta.inject.Inject;
import jakarta.ws.rs.client.Invocation;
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
import cloud.imagey.domain.contact.ContactRepository;
import cloud.imagey.domain.push.PushSubscription;
import cloud.imagey.domain.token.DecodedToken;
import cloud.imagey.domain.token.Token;
import cloud.imagey.domain.token.TokenService;
import cloud.imagey.domain.user.AccountDeletion;
import cloud.imagey.domain.user.AccountService;
import cloud.imagey.domain.user.AccountState;
import cloud.imagey.domain.user.DeviceId;
import cloud.imagey.domain.user.DeviceRepository;
import cloud.imagey.domain.user.User;
import cloud.imagey.domain.user.UserId;
import cloud.imagey.domain.user.UserRepository;
import cloud.imagey.infrastructure.ResourceConflictException;
import cloud.imagey.junit.GreenMail;

// ADR 0024: scheduling, locking and cancelling the deletion of an account.
@GreenMail
@MonoMeecrowaveConfig
public class AccountResourceTest {

    private static final File TEST_DATA_DIRECTORY = new File("src/test/resources/data");
    private static final DeviceId DEVICE = new DeviceId("1fd4f9f5-4b06-4cf3-8e86-a2e609a8e30c");

    @ConfigurationInject
    private static Meecrowave.Builder config;
    @Inject
    @ConfigProperty(name = "root.path")
    private String rootPath;
    @Inject
    private TokenService tokenService;
    @Inject
    private AccountService accountService;
    @Inject
    private UserRepository userRepository;
    @Inject
    private DeviceRepository deviceRepository;
    @Inject
    private ContactRepository contactRepository;

    private final User mary = UserFactory.mary();
    private final User laura = UserFactory.laura();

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
        accountService.clearCache();
    }

    @Test
    @DisplayName("A fresh, device-bound session schedules the deletion; the account is locked, but can be cancelled")
    void scheduleLockAndCancel() {
        Response scheduled = requestDeletion(marysSession(Instant.now()), UserFactory.MARY_EMAIL.address());

        assertThat(scheduled.getStatus()).isEqualTo(202);
        assertThat(scheduled.readEntity(String.class)).contains("deleteAfter");
        assertThat(accountService.state(mary)).isEqualTo(AccountState.DELETION_SCHEDULED);
        assertThat(get(mary, "documents/" + mary.id().id(), mary).getStatus()).isEqualTo(423);
        Response status = get(mary, "status", mary);
        assertThat(status.getStatus()).isEqualTo(200);
        assertThat(status.readEntity(String.class)).contains("DELETION_SCHEDULED").contains("deleteAfter");
        assertThat(get(mary, "public-keys/0", mary).getStatus()).isEqualTo(200);

        assertThat(cancel(mary).getStatus()).isEqualTo(204);
        assertThat(accountService.state(mary)).isEqualTo(AccountState.ACTIVE);
        assertThat(get(mary, "documents/" + mary.id().id(), mary).getStatus()).isEqualTo(200);
        assertThat(cancel(mary).getStatus()).isEqualTo(404);
    }

    @Test
    @DisplayName("A session that is not bound to a device cannot schedule the deletion")
    void unboundSessionIsForbidden() {
        Cookie unbound = cookie(mary, Optional.empty(), Optional.of(Instant.now()));

        assertThat(requestDeletion(unbound, UserFactory.MARY_EMAIL.address()).getStatus()).isEqualTo(403);
        assertThat(accountService.state(mary)).isEqualTo(AccountState.ACTIVE);
    }

    @Test
    @DisplayName("A device that any session can register, but no other device has activated, cannot schedule the deletion")
    void pendingDeviceIsForbidden() throws IOException {
        DeviceId pending = new DeviceId("5b0f4a53-6f0c-4d0e-9d0c-0c6f3f0f7a11");
        Cookie stolen = cookie(mary, Optional.empty(), Optional.empty());
        String publicKey = java.nio.file.Files.readString(new File(TEST_DATA_DIRECTORY,
            mary.id().id() + "/devices/" + DEVICE.id() + "/public-keys/0.json").toPath());
        Response registered = builder(mary, "devices/" + pending.id() + "/public-keys", stolen).post(json(publicKey));
        assertThat(registered.getStatus()).isEqualTo(200);
        // The session a freshly answered challenge of the new device leads to.
        Cookie bound = cookie(mary, Optional.of(pending), Optional.of(Instant.now()));

        assertThat(requestDeletion(bound, UserFactory.MARY_EMAIL.address()).getStatus()).isEqualTo(403);
        assertThat(accountService.state(mary)).isEqualTo(AccountState.ACTIVE);
    }

    @Test
    @DisplayName("A challenge older than five minutes (or none) has to be answered again")
    void staleChallengeNeedsReauthentication() {
        Response stale = requestDeletion(marysSession(Instant.now().minus(Duration.ofMinutes(6))),
            UserFactory.MARY_EMAIL.address());
        Response none = requestDeletion(cookie(mary, Optional.of(DEVICE), Optional.empty()),
            UserFactory.MARY_EMAIL.address());

        assertThat(stale.getStatus()).isEqualTo(401);
        assertThat(stale.getHeaderString("WWW-Authenticate")).isEqualTo("reauthenticate");
        assertThat(none.getStatus()).isEqualTo(401);
        assertThat(accountService.state(mary)).isEqualTo(AccountState.ACTIVE);
    }

    @Test
    @DisplayName("An address that does not belong to the account is refused")
    void foreignAddressIsForbidden() {
        Response response = requestDeletion(marysSession(Instant.now()), UserFactory.ALICE_EMAIL.address());

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(accountService.state(mary)).isEqualTo(AccountState.ACTIVE);
    }

    @Test
    @DisplayName("The deletion cannot be scheduled twice")
    void secondRequestConflicts() {
        requestDeletion(marysSession(Instant.now()), UserFactory.MARY_EMAIL.address());

        // The locked owner cannot even ask again: every request but status and cancel is a 423.
        assertThat(requestDeletion(marysSession(Instant.now()), UserFactory.MARY_EMAIL.address()).getStatus())
            .isEqualTo(423);
    }

    @Test
    @DisplayName("Others may still read what a locked account owns, but cannot add to it")
    void othersCanReadButNotWrite() {
        requestDeletion(marysSession(Instant.now()), UserFactory.MARY_EMAIL.address());

        assertThat(get(mary, "status", laura).getStatus()).isEqualTo(200);
        Response write = builder(mary, "deletion", cookie(laura, Optional.empty(), Optional.empty())).delete();
        assertThat(write.getStatus()).isEqualTo(423);
    }

    @Test
    @DisplayName("The sweep finds exactly the accounts whose grace period is over, oldest first")
    void findsDueDeletions() {
        Instant now = Instant.parse("2027-01-10T10:00:00Z");
        userRepository.scheduleDeletion(mary, new AccountDeletion(now, now.minusSeconds(60), "index/email-hash/x", false));
        userRepository.scheduleDeletion(laura, new AccountDeletion(now, now.plusSeconds(60), "index/email-hash/y", false));

        assertThat(userRepository.findDueDeletions(now)).containsExactly(mary);
        assertThat(userRepository.findDueDeletions(now.plusSeconds(120))).containsExactly(mary, laura);
        assertThat(userRepository.cancelDeletion(laura)).isTrue();
        assertThat(userRepository.findDueDeletions(now.plusSeconds(120))).containsExactly(mary);
    }

    @Test
    @DisplayName("Scheduling removes the push subscriptions, and cannot be repeated")
    void schedulingRemovesPushSubscriptions() {
        String key = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[65]);
        String auth = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[16]);
        deviceRepository.storePushSubscription(mary, DEVICE,
            new PushSubscription("https://fcm.googleapis.com/fcm/send/x", key, auth));

        // Outside of a request there is no domain to send the info mail from: that must not undo the lock.
        accountService.scheduleDeletion(mary, UserFactory.MARY_EMAIL);

        assertThat(deviceRepository.loadPushSubscriptions(mary)).isEmpty();
        assertThatThrownBy(() -> accountService.scheduleDeletion(mary, UserFactory.MARY_EMAIL))
            .isInstanceOf(ResourceConflictException.class);
    }

    @Test
    @DisplayName("The remembered state of an account expires, and the memory is bounded")
    void rememberedStateExpiresAndIsBounded() throws InterruptedException {
        assertThat(accountService.state(mary)).isEqualTo(AccountState.ACTIVE);
        // Changed behind the back of this instance, as another instance would.
        Instant now = Instant.now();
        userRepository.scheduleDeletion(mary, new AccountDeletion(now, now.plusSeconds(60), "index/email-hash/x", false));
        assertThat(accountService.state(mary)).isEqualTo(AccountState.ACTIVE);
        Thread.sleep(1100);
        assertThat(accountService.state(mary)).isEqualTo(AccountState.DELETION_SCHEDULED);

        for (int i = 0; i < 10_001; i++) {
            accountService.state(new User(new UserId("unknown-" + i)));
        }
        assertThat(accountService.state(mary)).isEqualTo(AccountState.DELETION_SCHEDULED);
    }

    @Test
    @DisplayName("The counterparts of an account are found, an unreadable entry is skipped")
    void findsCounterparts() throws IOException {
        java.nio.file.Files.writeString(
            new File(rootPath, mary.id().id() + "/contact-requests/garbage.json").toPath(), "not json");

        assertThat(contactRepository.findCounterparts(mary)).isNotEmpty().doesNotContain(mary);
    }

    @Test
    @DisplayName("The time of the last answered challenge is read from the token, an unreadable one counts as none")
    void readsAuthTime() {
        Token token = tokenService.generateAuthenticationToken(mary, ONE_DAY, false, Optional.empty(),
            Optional.of(Instant.ofEpochMilli(1_800_000_000_000L)));
        DecodedToken fresh = tokenService.decode(token).orElseThrow();
        DecodedToken broken = new DecodedToken(new com.nimbusds.jwt.JWTClaimsSet.Builder()
            .claim(TokenService.AUTH_TIME_CLAIM, "yesterday").build());

        assertThat(fresh.authTime()).contains(Instant.ofEpochMilli(1_800_000_000_000L));
        assertThat(broken.authTime()).isEmpty();
    }

    private Cookie marysSession(Instant authTime) {
        return cookie(mary, Optional.of(DEVICE), Optional.of(authTime));
    }

    private Cookie cookie(User user, Optional<DeviceId> device, Optional<Instant> authTime) {
        return new Cookie("token", tokenService
            .generateAuthenticationToken(user, ONE_DAY, false, device, authTime).token());
    }

    private Response requestDeletion(Cookie session, String email) {
        return builder(mary, "deletion", session).post(json("{\"email\":\"" + email + "\"}"));
    }

    private Response cancel(User user) {
        return builder(user, "deletion", cookie(user, Optional.empty(), Optional.empty())).delete();
    }

    private Response get(User owner, String path, User caller) {
        return builder(owner, path, cookie(caller, Optional.empty(), Optional.empty())).get();
    }

    private Invocation.Builder builder(User owner, String path, Cookie session) {
        var target = newClient().target("http://localhost:" + config.getHttpPort()).path("users").path(owner.id().id());
        for (String segment : path.split("/")) {
            target = target.path(segment);
        }
        return target.request().cookie(session);
    }
}
