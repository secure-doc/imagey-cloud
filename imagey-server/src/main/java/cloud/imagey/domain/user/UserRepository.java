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

import java.io.StringReader;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.json.Json;
import jakarta.json.JsonObject;
import jakarta.json.JsonReader;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import cloud.imagey.domain.common.AbstractUserFileRepository;
import cloud.imagey.domain.encryption.PublicKey;
import cloud.imagey.domain.token.Kid;
import cloud.imagey.infrastructure.ResourceConflictException;
import cloud.imagey.infrastructure.ResourceNotFoundException;
import cloud.imagey.infrastructure.storage.ListResult;
import cloud.imagey.infrastructure.storage.StoredObject;

@ApplicationScoped
public class UserRepository extends AbstractUserFileRepository {

    private static final Logger LOG = LogManager.getLogger(UserRepository.class);

    // Not empty: an object store cannot represent "a home directory with nothing in it" the way a
    // bare `mkdir` could, so registration needs a real key to create-only against. Content is a
    // placeholder today, but the key stays room for future per-account metadata without a migration.
    private static final String ACCOUNT_MARKER_CONTENT = "{}";
    private static final String PENDING_DELETION = "index/pending-deletion";
    private static final DateTimeFormatter INDEX_TIME =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    public void persist(User user) {
        if (!putIfAbsent(accountMarker(user), ACCOUNT_MARKER_CONTENT.getBytes(UTF_8))) {
            throw new ResourceConflictException("The account exists already");
        }
    }

    public boolean exists(User user) {
        return exists(accountMarker(user));
    }

    /**
     * Whether {@code user} has actually completed registration, as opposed to merely having a
     * pending invitation on file - which {@link cloud.imagey.domain.contact.ContactRepository#persist}
     * creates for a not-yet-registered invitee, without ever touching the account marker.
     * Registration stores the main public key under kid {@code 0} as its last step (see
     * {@link cloud.imagey.domain.user.UserService#register}), so its presence is the marker. Used
     * for register-vs-login routing and the invite flow, where a pending invitation must still count
     * as "no account yet".
     */
    public boolean isRegistered(User user) {
        return exists(join(getUserPrefix(user), "public-keys", "0.json"));
    }

    public Optional<String> loadPublicKey(User user, Kid kid) {
        return findString(join(getUserPrefix(user), "public-keys", kid.id() + ".json"));
    }

    public void storePublicKey(User user, Kid kid, PublicKey publicKey) {
        createIfAbsent(join(getUserPrefix(user), "public-keys", kid.id() + ".json"), publicKey.key());
    }

    // ADR 0024 ----------------------------------------------------------------------------------

    /** The scheduled deletion of {@code user}, if any. */
    public Optional<AccountDeletion> findDeletion(User user) {
        return findString(accountMarker(user)).flatMap(UserRepository::parseDeletion);
    }

    /**
     * Schedules the deletion. A conditional write (ADR 0011), so two concurrent requests cannot
     * both succeed.
     *
     * @return {@code false} if a deletion was scheduled already
     */
    public boolean scheduleDeletion(User user, AccountDeletion deletion) {
        StoredObject marker = get(accountMarker(user)).orElseThrow(() -> new ResourceNotFoundException(user.id().id()));
        if (parseDeletion(new String(marker.content(), UTF_8)).isPresent()) {
            return false;
        }
        if (!putIfVersionMatches(accountMarker(user), toJson(deletion).getBytes(UTF_8), marker.version())) {
            return false;
        }
        put(pendingKey(user, deletion.deleteAfter()), "");
        return true;
    }

    /** Marks the purge as started; the same conditional write is the lease. Repeating it is harmless. */
    public void markPurging(User user, AccountDeletion deletion) {
        StoredObject marker = get(accountMarker(user)).orElseThrow(() -> new ResourceNotFoundException(user.id().id()));
        AccountDeletion current = parseDeletion(new String(marker.content(), UTF_8))
            .orElseThrow(() -> new ResourceNotFoundException("No deletion scheduled for " + user.id().id()));
        if (!current.purging() && !putIfVersionMatches(
            accountMarker(user), toJson(deletion.asPurging()).getBytes(UTF_8), marker.version())) {
            throw new ResourceConflictException("The account changed while the purge started");
        }
    }

    /**
     * Cancels a scheduled deletion.
     *
     * @return {@code false} if there was none to cancel, or the purge has begun already
     */
    public boolean cancelDeletion(User user) {
        StoredObject marker = get(accountMarker(user)).orElse(null);
        if (marker == null) {
            return false;
        }
        Optional<AccountDeletion> deletion = parseDeletion(new String(marker.content(), UTF_8));
        if (deletion.isEmpty() || deletion.get().purging()) {
            return false;
        }
        if (!putIfVersionMatches(accountMarker(user), ACCOUNT_MARKER_CONTENT.getBytes(UTF_8), marker.version())) {
            return false;
        }
        delete(pendingKey(user, deletion.get().deleteAfter()));
        return true;
    }

    /** The accounts whose grace period is over at {@code now}, oldest first. */
    public List<User> findDueDeletions(Instant now) {
        String limit = INDEX_TIME.format(now);
        return list(PENDING_DELETION).keys().stream()
            .map(key -> key.substring(key.lastIndexOf('/') + 1))
            .sorted()
            .takeWhile(name -> name.substring(0, name.indexOf('-')).compareTo(limit) <= 0)
            .map(name -> new User(new UserId(name.substring(name.indexOf('-') + 1))))
            .toList();
    }

    /** Removes the account marker - the last but one step of the purge. */
    public void deleteMarker(User user) {
        delete(accountMarker(user));
    }

    /** Removes the entry of {@code user} from the pending-deletion index, whatever time it is filed under. */
    public void deletePending(User user) {
        list(PENDING_DELETION).keys().stream()
            .filter(key -> key.endsWith("-" + user.id().id()))
            .forEach(this::delete);
    }

    /** Removes everything below {@code <userId>/} except the account marker (the purge, step 2). */
    public void deleteTree(User user) {
        String marker = accountMarker(user);
        deleteBelow(getUserPrefix(user) + "/", marker);
    }

    private void deleteBelow(String prefix, String except) {
        ListResult result = list(prefix.substring(0, prefix.length() - 1));
        result.keys().stream().filter(key -> !key.equals(except)).forEach(this::delete);
        result.commonPrefixes().forEach(sub -> deleteBelow(sub.endsWith("/") ? sub : sub + "/", except));
    }

    private String pendingKey(User user, Instant deleteAfter) {
        return join(PENDING_DELETION, INDEX_TIME.format(deleteAfter) + "-" + user.id().id());
    }

    private static String toJson(AccountDeletion deletion) {
        return Json.createObjectBuilder()
            .add("deletion", Json.createObjectBuilder()
                .add("requestedAt", deletion.requestedAt().toString())
                .add("deleteAfter", deletion.deleteAfter().toString())
                .add("emailIndexKey", deletion.emailIndexKey())
                .add("purging", deletion.purging()))
            .build().toString();
    }

    private static Optional<AccountDeletion> parseDeletion(String json) {
        try (JsonReader reader = Json.createReader(new StringReader(json))) {
            JsonObject deletion = reader.readObject().getJsonObject("deletion");
            if (deletion == null) {
                return Optional.empty();
            }
            return Optional.of(new AccountDeletion(
                Instant.parse(deletion.getString("requestedAt")),
                Instant.parse(deletion.getString("deleteAfter")),
                deletion.getString("emailIndexKey"),
                deletion.getBoolean("purging", false)));
        } catch (RuntimeException e) {
            LOG.warn("Unreadable account marker, treating the account as active", e);
            return Optional.empty();
        }
    }

    private String accountMarker(User user) {
        return join(getUserPrefix(user), "account.json");
    }
}
