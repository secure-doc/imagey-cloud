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

import static org.apache.commons.io.FileUtils.copyDirectory;
import static org.apache.commons.io.FileUtils.deleteQuietly;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.io.IOException;
import java.time.Instant;

import jakarta.inject.Inject;

import org.apache.meecrowave.junit5.MonoMeecrowaveConfig;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import cloud.imagey.UserFactory;
import cloud.imagey.junit.GreenMail;

// ADR 0024: the sweep that removes accounts whose grace period is over.
@GreenMail
@MonoMeecrowaveConfig
public class AccountPurgeServiceTest {

    private static final File TEST_DATA_DIRECTORY = new File("src/test/resources/data");

    @Inject
    @ConfigProperty(name = "root.path")
    private String rootPath;
    @Inject
    private AccountPurgeService purgeService;
    @Inject
    private UserRepository userRepository;
    @Inject
    private UserMappingService userMappingService;
    @Inject
    private AccountService accountService;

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
    @DisplayName("An account whose grace period is over loses everything, and its address is free again")
    void purgesDueAccount() {
        schedule(mary, Instant.now().minusSeconds(5));
        schedule(laura, Instant.now().plusSeconds(3600));

        int purged = purgeService.purgeDue();

        assertThat(purged).isEqualTo(1);
        assertThat(filesOf(mary)).isEmpty();
        assertThat(userMappingService.findUserId(UserFactory.MARY_EMAIL)).isEmpty();
        assertThat(userRepository.findDueDeletions(Instant.now().plusSeconds(7200))).containsExactly(laura);
        assertThat(accountService.state(mary)).isEqualTo(AccountState.ACTIVE);
        // A neighbour that is not due yet, and one that never asked, are left alone.
        assertThat(filesOf(laura)).isNotEmpty();
        assertThat(new File(rootPath, UserFactory.BILL_ID.id() + "/account.json")).exists();
        assertThat(userMappingService.findUserId(UserFactory.LAURA_EMAIL)).isPresent();
    }

    @Test
    @DisplayName("A purge that was interrupted is finished by the next sweep")
    void resumesInterruptedPurge() {
        AccountDeletion deletion = schedule(mary, Instant.now().minusSeconds(5));
        userRepository.markPurging(mary, deletion);
        userRepository.deleteTree(mary);
        // The sweep stopped before it removed the index entry; the account is still marked.
        assertThat(userRepository.findDeletion(mary)).get().extracting(AccountDeletion::purging).isEqualTo(true);
        assertThat(accountService.state(mary)).isEqualTo(AccountState.PURGING);

        assertThat(purgeService.purgeDue()).isEqualTo(1);

        assertThat(userMappingService.findUserId(UserFactory.MARY_EMAIL)).isEmpty();
        assertThat(filesOf(mary)).isEmpty();
        assertThat(purgeService.purgeDue()).isZero();
    }

    @Test
    @DisplayName("A cancelled deletion is not purged, and a leftover index entry is removed")
    void cancelledDeletionIsKept() {
        schedule(mary, Instant.now().minusSeconds(5));
        assertThat(userRepository.cancelDeletion(mary)).isTrue();

        assertThat(purgeService.purgeDue()).isZero();

        assertThat(filesOf(mary)).isNotEmpty();
        assertThat(userRepository.cancelDeletion(mary)).isFalse();
    }

    @Test
    @DisplayName("A purge cannot be cancelled once it has begun")
    void cannotCancelPurging() {
        AccountDeletion deletion = schedule(mary, Instant.now().minusSeconds(5));
        userRepository.markPurging(mary, deletion);

        assertThat(userRepository.cancelDeletion(mary)).isFalse();
        assertThat(userRepository.scheduleDeletion(mary, deletion)).isFalse();
    }

    // The filesystem store leaves the (empty) directories behind; what counts is that no blob is left.
    private java.util.List<File> filesOf(User user) {
        File home = new File(rootPath, user.id().id());
        try (var files = java.nio.file.Files.walk(home.toPath())) {
            return files.map(java.nio.file.Path::toFile).filter(File::isFile).toList();
        } catch (IOException e) {
            return java.util.List.of();
        }
    }

    private AccountDeletion schedule(User user, Instant deleteAfter) {
        Instant requested = deleteAfter.minusSeconds(30L * 24 * 3600);
        String key = userMappingService.findIndexKey(
            user.equals(mary) ? UserFactory.MARY_EMAIL : UserFactory.LAURA_EMAIL, user).orElseThrow();
        AccountDeletion deletion = new AccountDeletion(requested, deleteAfter, key, false);
        assertThat(userRepository.scheduleDeletion(user, deletion)).isTrue();
        accountService.clearCache();
        return deletion;
    }
}
