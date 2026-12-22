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

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.Set;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import jakarta.validation.ValidationException;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import cloud.imagey.domain.document.DocumentId;
import cloud.imagey.domain.document.DocumentRepository;
import cloud.imagey.domain.push.MessagePayload;
import cloud.imagey.domain.push.PushEvent;
import cloud.imagey.domain.user.User;
import cloud.imagey.infrastructure.ResourceNotFoundException;
import cloud.imagey.infrastructure.TooManyRequestsException;
import cloud.imagey.infrastructure.federation.RateLimiter;

@ApplicationScoped
public class MessageService {

    private static final Logger LOG = LogManager.getLogger(MessageService.class);
    private static final int MAX_LIMITED_USERS = 10_000;
    private static final Duration LIMIT_WINDOW = Duration.ofMinutes(1);

    @Inject
    private MessageRepository messageRepository;
    @Inject
    private DocumentRepository documentRepository;
    @Inject
    private ContactService contactService;
    @Inject
    private Event<MessageSent> messageEvent;
    @Inject
    private Event<PushEvent> pushEvent;
    @Inject
    @ConfigProperty(name = "chat.messages.per-minute", defaultValue = "120")
    private int messagesPerMinute;
    @Inject
    private Clock clock;

    // Per instance: this server runs as one instance.
    private final RateLimiter rateLimiter = new RateLimiter(MAX_LIMITED_USERS);

    public Message sendMessage(
        User owner, DocumentId chatId, User sender, MessageContent encryptedContent, Set<User> notify)
            throws IOException {

        // RolesFilter grants "owner" to any caller who puts their own userId in {userId}, so a chat
        // member could address /{self}/documents/{chatId}/messages and silently create a stray
        // messages folder in their own tree - a 201 for a message nobody else can read. Messages
        // are single-copy (kept only in the chat owner's tree), so require the chat document to
        // actually exist there - or, before the inviter has created it, the sender to be the
        // invitee of an accepted exchange naming exactly this chat (ADR 0015 decision 4).
        if (!documentRepository.documentExists(owner, chatId)
            && !contactService.isProvisionalChatMember(owner, chatId, sender)) {
            throw new ResourceNotFoundException("Message refused: unknown chat");
        }
        if (encryptedContent.value().isBlank()) {
            throw new ValidationException("Message refused: no content");
        }
        requireWithinLimit(sender);
        Message message = messageRepository.persist(owner, chatId, sender, encryptedContent);
        messageEvent.fire(new MessageSent(owner, chatId));
        firePushEvents(owner, chatId, sender, message.id(), notify);
        LOG.debug("Message stored");
        return message;
    }

    // A sender may be a guest of another server, and the messages take up the space of the chat's owner
    private void requireWithinLimit(User sender) {
        rateLimiter.tryAcquire(sender.id().id(), messagesPerMinute, LIMIT_WINDOW, clock.instant()).ifPresent(wait -> {
            throw new TooManyRequestsException("Message refused: too many messages of this user", wait);
        });
    }

    // ADR 0020 decision 4: the client asserts who to notify, but only recipients that already pass
    // the ordinary chat access check actually get pushed - the header cannot be used to spam anyone
    // else. Never delays or fails the request: fired asynchronously, and a recipient without access
    // is silently skipped (logged at DEBUG), not rejected.
    private void firePushEvents(User owner, DocumentId chatId, User sender, MessageId messageId, Set<User> notify) {
        for (User recipient : notify) {
            if (recipient.equals(sender)) {
                continue;
            }
            if (recipient.equals(owner)
                || documentRepository.hasDirectGrant(owner, chatId, recipient)
                || contactService.isProvisionalChatMember(owner, chatId, recipient)) {
                pushEvent.fireAsync(new PushEvent(recipient, new MessagePayload(owner, chatId, messageId)));
            } else {
                LOG.debug("Push notification skipped: the recipient is no member of the chat");
            }
        }
    }
}
