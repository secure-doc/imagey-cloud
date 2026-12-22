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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import cloud.imagey.UserFactory;
import cloud.imagey.infrastructure.ResourceConflictException;
import cloud.imagey.infrastructure.ResourceNotFoundException;
import cloud.imagey.infrastructure.common.AbstractFileRepository;
import cloud.imagey.infrastructure.storage.BlobStore;
import cloud.imagey.infrastructure.storage.ListResult;
import cloud.imagey.infrastructure.storage.StoredObject;

// The conditional writes of the account deletion (ADR 0024) against a store whose compare-and-swap can be
// made to lose a race - something the filesystem store cannot be talked into on demand.
public class UserRepositoryTest {

    private final User mary = UserFactory.mary();
    private final Instant now = Instant.parse("2027-01-10T10:00:00Z");
    private final AccountDeletion deletion = new AccountDeletion(now, now.plusSeconds(3600), "index/email-hash/x", false);

    private MemoryStore store;
    private UserRepository repository;

    @BeforeEach
    void setUp() throws ReflectiveOperationException {
        store = new MemoryStore();
        repository = new UserRepository();
        Field field = AbstractFileRepository.class.getDeclaredField("blobStore");
        field.setAccessible(true);
        field.set(repository, store);
        repository.persist(mary);
    }

    @Test
    @DisplayName("Only an account that exists can schedule its deletion, and only once")
    void scheduleNeedsAnAccount() {
        assertThatThrownBy(() -> repository.scheduleDeletion(UserFactory.laura(), deletion))
            .isInstanceOf(ResourceNotFoundException.class);

        assertThat(repository.scheduleDeletion(mary, deletion)).isTrue();
        assertThat(repository.scheduleDeletion(mary, deletion)).isFalse();
        assertThat(repository.findDeletion(mary)).contains(deletion);
    }

    @Test
    @DisplayName("Scheduling that loses the race against another write changes nothing")
    void scheduleLosesRace() {
        store.failNextSwap = true;

        assertThat(repository.scheduleDeletion(mary, deletion)).isFalse();
        assertThat(repository.findDeletion(mary)).isEmpty();
        assertThat(repository.findDueDeletions(now.plusSeconds(7200))).isEmpty();
    }

    @Test
    @DisplayName("The purge can only start for an account with a scheduled deletion, and not against a concurrent write")
    void markPurgingNeedsADeletion() {
        assertThatThrownBy(() -> repository.markPurging(UserFactory.laura(), deletion))
            .isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> repository.markPurging(mary, deletion)).isInstanceOf(ResourceNotFoundException.class);

        repository.scheduleDeletion(mary, deletion);
        store.failNextSwap = true;
        assertThatThrownBy(() -> repository.markPurging(mary, deletion)).isInstanceOf(ResourceConflictException.class);

        repository.markPurging(mary, deletion);
        repository.markPurging(mary, deletion);
        assertThat(repository.findDeletion(mary)).get().extracting(AccountDeletion::purging).isEqualTo(true);
    }

    @Test
    @DisplayName("Cancelling needs a scheduled deletion that is not purging, and does not win against a concurrent write")
    void cancelRules() {
        assertThat(repository.cancelDeletion(UserFactory.laura())).isFalse();
        assertThat(repository.cancelDeletion(mary)).isFalse();

        repository.scheduleDeletion(mary, deletion);
        store.failNextSwap = true;
        assertThat(repository.cancelDeletion(mary)).isFalse();
        assertThat(repository.findDeletion(mary)).isPresent();

        assertThat(repository.cancelDeletion(mary)).isTrue();
        assertThat(repository.findDueDeletions(now.plusSeconds(7200))).isEmpty();
    }

    @Test
    @DisplayName("An unreadable account marker counts as an active account")
    void unreadableMarkerIsActive() {
        store.put(mary.id().id() + "/account.json", "not json".getBytes(StandardCharsets.UTF_8));

        assertThat(repository.findDeletion(mary)).isEmpty();
    }

    @Test
    @DisplayName("The purge removes the whole tree, however deep, except the marker")
    void deleteTreeRemovesNestedBlobs() {
        store.put(mary.id().id() + "/documents/a/files/b/c.enc", new byte[] {1});
        store.put(mary.id().id() + "/documents/a/metadata.enc", new byte[] {1});
        store.put(UserFactory.laura().id().id() + "/documents/a/metadata.enc", new byte[] {1});

        repository.deleteTree(mary);

        assertThat(store.keys()).containsExactlyInAnyOrder(mary.id().id() + "/account.json",
            UserFactory.laura().id().id() + "/documents/a/metadata.enc");
    }

    private static final class MemoryStore implements BlobStore {

        private final TreeMap<String, byte[]> data = new TreeMap<>();
        private boolean failNextSwap;

        List<String> keys() {
            return new ArrayList<>(data.keySet());
        }

        @Override
        public Optional<StoredObject> get(String key) {
            return Optional.ofNullable(data.get(key)).map(content -> new StoredObject(content, version(content)));
        }

        @Override
        public boolean exists(String key) {
            return data.containsKey(key);
        }

        @Override
        public boolean putIfAbsent(String key, byte[] content) {
            return data.putIfAbsent(key, content) == null;
        }

        @Override
        public boolean putIfVersionMatches(String key, byte[] content, String expectedVersion) {
            boolean matches = !failNextSwap && version(data.get(key)).equals(expectedVersion);
            failNextSwap = false;
            if (matches) {
                data.put(key, content);
            }
            return matches;
        }

        @Override
        public void put(String key, byte[] content) {
            data.put(key, content);
        }

        @Override
        public ListResult list(String prefix, String delimiter) {
            List<String> keys = new ArrayList<>();
            List<String> prefixes = new ArrayList<>();
            data.keySet().stream().filter(key -> key.startsWith(prefix)).forEach(key -> {
                String rest = key.substring(prefix.length());
                int index = rest.indexOf(delimiter);
                if (index < 0) {
                    keys.add(key);
                } else if (!prefixes.contains(prefix + rest.substring(0, index + 1))) {
                    prefixes.add(prefix + rest.substring(0, index + 1));
                }
            });
            return new ListResult(keys, prefixes);
        }

        @Override
        public void delete(String key) {
            data.remove(key);
        }

        private static String version(byte[] content) {
            return Arrays.toString(content);
        }
    }
}
