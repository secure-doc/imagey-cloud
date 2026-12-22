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

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import jakarta.inject.Inject;
import jakarta.ws.rs.container.AsyncResponse;
import jakarta.ws.rs.container.TimeoutHandler;

import org.apache.meecrowave.junit5.MonoMeecrowaveConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import cloud.imagey.domain.contact.Message;
import cloud.imagey.domain.contact.MessageContent;
import cloud.imagey.domain.contact.MessageId;
import cloud.imagey.domain.contact.MessageRepository;
import cloud.imagey.domain.contact.MessageSent;
import cloud.imagey.domain.document.DocumentId;
import cloud.imagey.domain.user.User;
import cloud.imagey.domain.user.UserId;

@MonoMeecrowaveConfig
public class MessagePollingTest {

    @Inject
    private MessagePolling polling;
    @Inject
    private MessageRepository messageRepository;

    private final User owner = new User(new UserId("polling-owner"));
    private DocumentId chatId;
    private int waitingBefore;

    @BeforeEach
    void newChat() {
        chatId = new DocumentId(UUID.randomUUID().toString());
        waitingBefore = polling.waitingRequests();
    }

    @Test
    @DisplayName("An expired request is answered with no messages and forgotten")
    void expiredRequestIsForgotten() {
        Request request = receive(Optional.empty());
        assertThat(waiting()).isEqualTo(1);

        request.expire();

        assertThat(request.answers).containsExactly(List.of());
        assertThat(waiting()).isZero();
    }

    @Test
    @DisplayName("A request is answered with all new messages, also if the event of the later one comes first")
    void allNewMessages() {
        Request request = receive(Optional.empty());
        Message first = store();
        Message second = store();

        polling.onMessageSent(new MessageSent(owner, chatId));
        polling.onMessageSent(new MessageSent(owner, chatId));

        assertThat(request.answers).hasSize(1);
        assertThat(request.ids()).containsExactly(first.id(), second.id());
        assertThat(waiting()).isZero();
    }

    @Test
    @DisplayName("A message that is already stored is answered at once, even if its event was missed")
    void storedMessage() {
        Message message = store();

        assertThat(receive(Optional.empty()).ids()).containsExactly(message.id());
        assertThat(waiting()).isZero();
    }

    @Test
    @DisplayName("A request keeps waiting if the client already has the message")
    void knownMessage() {
        Message message = store();
        Request request = receive(Optional.of(message.id()));

        polling.onMessageSent(new MessageSent(owner, chatId));

        assertThat(request.answers).isEmpty();
        assertThat(waiting()).isEqualTo(1);
        request.expire();
    }

    private int waiting() {
        return polling.waitingRequests() - waitingBefore;
    }

    private Message store() {
        return messageRepository.persist(owner, chatId, owner, new MessageContent("message"));
    }

    private Request receive(Optional<MessageId> sinceId) {
        Request request = new Request();
        polling.receive(owner, chatId, sinceId, 1, request.response);
        return request;
    }

    /** A suspended request that records its answers. */
    private static final class Request {

        private final List<Object> answers = new ArrayList<>();
        private TimeoutHandler timeoutHandler;
        private final AsyncResponse response = (AsyncResponse) Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class<?>[] {AsyncResponse.class}, (proxy, method, arguments) -> switch (method.getName()) {
                case "setTimeoutHandler" -> {
                    timeoutHandler = (TimeoutHandler) arguments[0];
                    yield null;
                }
                case "resume" -> answers.add(arguments[0]);
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == arguments[0];
                default -> method.getReturnType() == boolean.class ? true : null;
            });

        private void expire() {
            timeoutHandler.handleTimeout(response);
        }

        private List<MessageId> ids() {
            return ((List<?>) answers.get(0)).stream().map(message -> ((Message) message).id()).toList();
        }
    }
}
