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
package cloud.imagey.domain.contact;

import static jakarta.json.bind.JsonbBuilder.create;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import cloud.imagey.domain.common.AbstractUserFileRepository;
import cloud.imagey.domain.document.DocumentId;
import cloud.imagey.domain.user.User;

@ApplicationScoped
public class MessageRepository extends AbstractUserFileRepository {

    private static final int LOCKS = 64;

    @Inject
    private Clock clock;

    // Per instance: this server runs as one instance.
    private final AtomicLong lastMillis = new AtomicLong();
    private final Object[] locks = Stream.generate(Object::new).limit(LOCKS).toArray();

    public Message persist(User owner, DocumentId chatId, User sender, MessageContent encryptedContent) {
        // Ids are assigned and stored in the same order: a client that already has a later message never
        // asks for an earlier one again.
        synchronized (locks[Math.floorMod(chatId.hashCode(), locks.length)]) {
            return persist(owner, chatId, sender, encryptedContent, nextInstant());
        }
    }

    /** The current time, but later than that of every message before: the ids sort by it. */
    private Instant nextInstant() {
        return Instant.ofEpochMilli(lastMillis.updateAndGet(last -> Math.max(last + 1, clock.millis())));
    }

    private Message persist(User owner, DocumentId chatId, User sender, MessageContent encryptedContent, Instant now) {
        // One instant for both the id's prefix and the stored timestamp (ADR 0021).
        MessageId id = new MessageId(now);
        MessageTimestamp timestamp = new MessageTimestamp(now);
        Message message = new Message(sender, encryptedContent).withTimestamp(timestamp);
        String jsonContent = create().toJson(message);

        put(join(messagesPrefix(owner, chatId), id.value() + ".json"), jsonContent);

        return message
            .withId(id)
            .inChannel(new Channel(chatId.id()));
    }

    public Optional<Message> fetchMessage(User owner, DocumentId chatId, MessageId messageId) {
        String key = join(messagesPrefix(owner, chatId), messageId.value() + ".json");
        return findString(key).map(json -> withTimestampFallback(create().fromJson(json, Message.class).withId(messageId)));
    }

    public List<Message> fetchMessages(User owner, DocumentId chatId, Optional<MessageId> sinceId) {
        String prefix = messagesPrefix(owner, chatId);
        List<String> keys = list(prefix).keys().stream().filter(key -> key.endsWith(".json")).sorted().toList();

        List<Message> messages = new ArrayList<>();
        for (String key : keys) {
            String id = key.substring(prefix.length() + 1).replace(".json", "");
            if (sinceId.isEmpty() || new MessageId(id).compareTo(sinceId.get()) > 0) {
                Message message = create().fromJson(readString(key), Message.class);
                messages.add(withTimestampFallback(message.withId(new MessageId(id))));
            }
        }
        return messages;
    }

    /** The timestamp of the newest message, or empty for a chat without messages. */
    public Optional<MessageTimestamp> findLatestTimestamp(User owner, DocumentId chatId) {
        String prefix = messagesPrefix(owner, chatId);
        return list(prefix).keys().stream()
            .filter(key -> key.endsWith(".json"))
            .max(String::compareTo)
            .map(key -> {
                String id = key.substring(prefix.length() + 1).replace(".json", "");
                Message message = create().fromJson(readString(key), Message.class);
                return withTimestampFallback(message.withId(new MessageId(id))).timestamp();
            });
    }

    // Messages stored before the server stamped them carry no timestamp; their id still starts with
    // the creation time in milliseconds (ADR 0021).
    private Message withTimestampFallback(Message message) {
        return message.timestamp() != null ? message : message.withTimestamp(message.id().timestamp());
    }

    private String messagesPrefix(User owner, DocumentId chatId) {
        return join(getUserPrefix(owner), "documents", chatId.id(), "messages");
    }
}
