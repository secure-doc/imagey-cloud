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

import static java.util.Collections.emptyList;
import static java.util.concurrent.TimeUnit.SECONDS;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.AsyncResponse;

import cloud.imagey.domain.contact.Message;
import cloud.imagey.domain.contact.MessageId;
import cloud.imagey.domain.contact.MessageRepository;
import cloud.imagey.domain.contact.MessageSent;
import cloud.imagey.domain.document.DocumentId;
import cloud.imagey.domain.user.User;

/**
 * The requests that wait for new messages of a chat (long polling). They are kept in memory, so this works
 * with one server instance only.
 */
@ApplicationScoped
public class MessagePolling {

    @Inject
    private MessageRepository messageRepository;

    private final Map<Chat, Set<Waiting>> waitingRequests = new ConcurrentHashMap<>();

    /**
     * Answers with the messages after {@code sinceId}: at once if there are any, otherwise as soon as one
     * arrives, or with none after {@code timeoutSeconds}.
     */
    public void receive(User owner, DocumentId chatId, Optional<MessageId> sinceId, long timeoutSeconds, AsyncResponse response) {
        Chat chat = new Chat(owner, chatId);
        Waiting waiting = new Waiting(sinceId, response);
        response.setTimeout(timeoutSeconds, SECONDS);
        response.setTimeoutHandler(expired -> {
            remove(chat, waiting);
            expired.resume(emptyList());
        });
        // Registered before the messages are read: one that arrives in between would be missed otherwise
        add(chat, waiting);
        answer(chat, waiting, new HashMap<>());
    }

    /**
     * Reads the messages again instead of passing on the one just sent: of two messages sent at the same time,
     * the event of the later one may come first, and the client would never ask for the earlier one again.
     */
    public void onMessageSent(@Observes MessageSent event) {
        Chat chat = new Chat(event.owner(), event.chatId());
        // Most clients wait for the same messages, so these are read only once
        Map<Optional<MessageId>, List<Message>> messages = new HashMap<>();
        waitingRequests.getOrDefault(chat, Set.of()).forEach(waiting -> answer(chat, waiting, messages));
    }

    int waitingRequests() {
        return waitingRequests.values().stream().mapToInt(Set::size).sum();
    }

    private void answer(Chat chat, Waiting waiting, Map<Optional<MessageId>, List<Message>> known) {
        try {
            List<Message> messages = known.computeIfAbsent(
                waiting.sinceId(), sinceId -> messageRepository.fetchMessages(chat.owner(), chat.chatId(), sinceId));
            if (!messages.isEmpty()) {
                remove(chat, waiting);
                waiting.response().resume(messages);
            }
        } catch (RuntimeException e) {
            // Fails the waiting request only, not the one that sent the message
            remove(chat, waiting);
            waiting.response().resume(e);
        }
    }

    private void add(Chat chat, Waiting waiting) {
        waitingRequests.compute(chat, (key, requests) -> {
            Set<Waiting> result = requests == null ? ConcurrentHashMap.newKeySet() : requests;
            result.add(waiting);
            return result;
        });
    }

    private void remove(Chat chat, Waiting waiting) {
        waitingRequests.computeIfPresent(chat, (key, requests) -> {
            requests.remove(waiting);
            return requests.isEmpty() ? null : requests;
        });
    }

    private record Chat(User owner, DocumentId chatId) {
    }

    private record Waiting(Optional<MessageId> sinceId, AsyncResponse response) {
    }
}
