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

import static cloud.imagey.domain.contact.ContactStatus.ACCEPTED;
import static cloud.imagey.domain.contact.ContactStatus.DENIED;
import static cloud.imagey.domain.contact.ContactStatus.INVITED;
import static cloud.imagey.domain.contact.ContactStatus.RECEIVED;
import static cloud.imagey.domain.token.TokenService.ONE_WEEK;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.validation.ValidationException;

import org.eclipse.microprofile.config.inject.ConfigProperty;

import cloud.imagey.domain.document.DocumentId;
import cloud.imagey.domain.document.DocumentRepository;
import cloud.imagey.domain.encryption.EncryptedSharedKey;
import cloud.imagey.domain.encryption.EncryptedSymmetricKey;
import cloud.imagey.domain.encryption.PublicKey;
import cloud.imagey.domain.mail.Email;
import cloud.imagey.domain.mail.EmailAction;
import cloud.imagey.domain.mail.EmailBody;
import cloud.imagey.domain.mail.EmailSubject;
import cloud.imagey.domain.mail.EmailTemplate;
import cloud.imagey.domain.mail.MailService;
import cloud.imagey.domain.push.ContactAcceptedPayload;
import cloud.imagey.domain.push.ContactRequestPayload;
import cloud.imagey.domain.push.PushEvent;
import cloud.imagey.domain.token.Kid;
import cloud.imagey.domain.token.Token;
import cloud.imagey.domain.token.TokenService;
import cloud.imagey.domain.user.DomainName;
import cloud.imagey.domain.user.RegistrationSettings;
import cloud.imagey.domain.user.User;
import cloud.imagey.domain.user.UserId;
import cloud.imagey.domain.user.UserMappingService;
import cloud.imagey.domain.user.UserRepository;
import cloud.imagey.infrastructure.ResourceConflictException;
import cloud.imagey.infrastructure.ResourceForbiddenException;
import cloud.imagey.infrastructure.ResourceNotFoundException;
import cloud.imagey.infrastructure.TooManyRequestsException;
import cloud.imagey.infrastructure.federation.RateLimiter;

@ApplicationScoped
public class ContactService {

    private static final int MAX_LIMITED_USERS = 10_000;
    private static final Duration LIMIT_WINDOW = Duration.ofDays(1);

    @Inject
    private TokenService tokenService;
    @Inject
    private MailService mailService;
    @Inject
    private UserRepository userRepository;
    @Inject
    private UserMappingService userMappingService;
    @Inject
    private ContactRepository contactRepository;
    @Inject
    private DocumentRepository documentRepository;
    @Inject
    private RegistrationSettings registrationSettings;
    @Inject
    private Provider<DomainName> currentDomain;
    @Inject
    @ConfigProperty(name = "secure-doc.urls")
    private List<DomainName> allowedUrls;
    @Inject
    @ConfigProperty(name = "mail.invitation.subject")
    private EmailSubject invitationSubject;
    @Inject
    @ConfigProperty(name = "mail.invitation.body")
    private EmailBody invitationBody;
    @Inject
    @ConfigProperty(name = "mail.invitation.action")
    private String invitationAction;
    // How the mail names an inviter whose client does not know their address
    @Inject
    @ConfigProperty(name = "mail.invitation.unknown-inviter")
    private String unknownInviter;
    // The default lives here, not in the main microprofile-config.properties, because a value there
    // would compete with the one of the test configuration.
    @Inject
    @ConfigProperty(name = "contact-requests.per-day", defaultValue = "50")
    private int requestsPerDay;
    @Inject
    private Clock clock;
    @Inject
    private Event<PushEvent> pushEvent;

    // Per instance: this server runs as one instance.
    private final RateLimiter rateLimiter = new RateLimiter(MAX_LIMITED_USERS);

    /**
     * @param sender        the inviting account
     * @param senderEmail   the inviter's address, supplied by their client - used only to name the
     *                      inviter in the invitation email, never stored. Empty if the client does not
     *                      know it; an address that is not the one of the inviter is refused
     * @param recipient     the address being invited; resolved to (or assigned) a {@link UserId} so
     *                      the pending request can be filed in the invitee's tree even before they
     *                      register
     * @param key           the inviter's public main key, stored on the request for the invitee to
     *                      derive the chat key on accept (ADR 0015)
     * @param publicProfileId the inviter's "public-profile" Document id, nullable - carried along so the
     *                      invitee can share their own public-profile with the inviter once
     *                      accepted, without a separate round-trip
     * @param chatId        the id of the chat the inviter will own (ADR 0015), chosen by their client;
     *                      it must not name an existing document in the inviter's tree, because the
     *                      invitee gets provisional access to its messages once they accept
     * @param contactInfo   the inviter's name and address, encrypted by their client for the invitee
     *                      (ADR 0016), nullable - stored verbatim
     * @return the invitee (by minted/resolved {@link UserId}) if a fresh request was filed, or
     *         empty if an exchange between the two already existed; an invitee who is not registered
     *         yet gets another mail then
     */
    public Optional<User> invite(
        User sender, Email senderEmail, Email recipient, PublicKey key, DocumentId publicProfileId, DocumentId chatId,
        EncryptedContactInfo contactInfo) throws IOException {
        DomainName domain = currentDomain.get();
        validateMailData(domain, sender, senderEmail, recipient);
        validateNewChatId(sender, chatId);

        // Resolve the invitee's userId without touching the global mapping write-lock when they are
        // already known. A miss means the address has never been seen, so it can have neither an
        // account nor an existing exchange - we only mint an id below, once we know a fresh request
        // is actually being filed.
        User recipientUser = userMappingService.findUserId(recipient).map(User::new).orElse(null);
        // "Registered", not merely "has a home directory": ContactRepository.persist creates the
        // invitee's tree, so a pending invite from someone else must not make this look like an
        // existing account (which would suppress the invitation email and mis-route the invitee to
        // a login link instead of registration).
        boolean registered = recipientUser != null && userRepository.isRegistered(recipientUser);
        ContactExchange currentExchange = recipientUser == null
            ? null
            : contactRepository.getContactExchange(sender, recipientUser).orElse(null);
        if (isDeniedRequestOf(sender, currentExchange)) {
            throw new ResourceConflictException("Contact request rejected");
        }
        if (currentExchange != null && currentExchange.status() != DENIED) {
            // A pending or completed exchange between these two already exists; it stays as it is.
            if (!registered) {
                repeatInvitation(domain, sender, senderEmail, recipient);
            }
            return Optional.empty();
        }

        requireInvitationsAllowed(registered);
        requireWithinLimit(sender);

        if (!registered) {
            // Before the request is filed: if the mail cannot be sent, the inviter can simply try again.
            sendInvitation(domain, sender, senderEmail, recipient);
        }
        // A fresh request is being filed: mint (or look up) the invitee's userId now so the pending
        // request lands in their tree and the mapping already resolves once they register.
        if (recipientUser == null) {
            recipientUser = new User(userMappingService.registerUser(recipient));
        }
        contactRepository.persist(new ContactExchange(
            sender, recipientUser, INVITED, key, chatId, null, publicProfileId, contactInfo));
        if (registered) {
            // Unregistered recipients have no device to push to yet - they only got the email above.
            pushEvent.fireAsync(new PushEvent(recipientUser, new ContactRequestPayload()));
        }
        return Optional.of(recipientUser);
    }

    // Block only the party whose request was denied from re-sending it. The party that did the declining
    // stays free to invite the other side - their fresh INVITED exchange overwrites the stale DENIED one.
    private static boolean isDeniedRequestOf(User sender, ContactExchange exchange) {
        return exchange != null && exchange.status() == DENIED && sender.equals(exchange.inviter());
    }

    // The link of the first mail expires after a week, and the mail may have got lost.
    private void repeatInvitation(DomainName domain, User sender, Email senderEmail, Email recipient) {
        requireInvitationsAllowed(false);
        requireWithinLimit(sender);
        sendInvitation(domain, sender, senderEmail, recipient);
    }

    // The invitee accepts the request as the last step of registration; they read the inviter's public
    // main key straight off their own persisted contact-request entry (GET
    // /users/{invitee}/contact-requests) rather than from the link.
    private void sendInvitation(DomainName domain, User sender, Email senderEmail, Email recipient) {
        Token token = tokenService.generateInvitationToken(recipient, ONE_WEEK);
        String link = domain.value() + "/invitations/" + token.token() + "?invited-by=" + sender.id().id();
        mailService.send(recipient, new EmailTemplate(
            new Email("invitation@" + domain.getHost()),
            domain.getAppName(),
            invitationSubject,
            invitationBody,
            new EmailAction(invitationAction, link)
        ).formatted(domain.getAppName(), isKnown(senderEmail) ? senderEmail.address() : unknownInviter));
    }

    private void validateMailData(DomainName domain, User sender, Email senderEmail, Email recipient) {
        if (!allowedUrls.contains(domain)) {
            throw new ValidationException("Invalid client URL");
        }
        if (recipient == null) {
            throw new ValidationException("A contact request must carry an invitee.");
        }
        // Before the limit of requests, which a list of addresses would get past
        if (!recipient.isMailbox()) {
            throw new ValidationException("The address of the invitee is not valid.");
        }
        // Otherwise anybody could send invitations in the name of somebody else.
        if (isKnown(senderEmail) && userMappingService.findUserId(senderEmail).filter(sender.id()::equals).isEmpty()) {
            throw new ValidationException("The address of the inviter does not belong to them.");
        }
    }

    private static boolean isKnown(Email email) {
        return email != null && !email.address().isBlank();
    }

    // Counts requests to registered users, too: a limit for invitation mails only would reveal who is
    // registered, and withdrawn requests can be repeated.
    private void requireWithinLimit(User sender) {
        rateLimiter.tryAcquire(sender.id().id(), requestsPerDay, LIMIT_WINDOW, clock.instant()).ifPresent(wait -> {
            throw new TooManyRequestsException("Contact request refused: too many requests of this user", wait);
        });
    }

    // An unknown address would get an invitation mail and, by it, an account.
    private void requireInvitationsAllowed(boolean recipientRegistered) {
        if (!recipientRegistered && !registrationSettings.allowsInvitations()) {
            throw new ResourceForbiddenException("Inviting new users is not possible on this server");
        }
    }

    private void validateNewChatId(User inviter, DocumentId chatId) {
        if (chatId == null) {
            throw new ValidationException("A contact request must carry a chatId.");
        }
        if (documentRepository.documentExists(inviter, chatId)) {
            throw new ResourceConflictException("Document " + chatId.id() + " already exists");
        }
    }

    // Leg 2 of the handshake (ADR 0015), called by the invitee (see
    // ContactResource.updateContactRequest): they overwrite the inviter's public key from the
    // original invite with their own (so the inviter can derive the chat key) and hand over their own
    // entry for the chat key, wrapped under their "chats" document key - opaque to us, filed verbatim
    // under the chat document in confirmReceipt - and their own name and address, encrypted under the
    // chat key (ADR 0016), overwriting the inviter's. From now on the invitee is a provisional member of
    // the chat's messages (see isProvisionalChatMember).
    public void acceptInvitation(
        User invitee, User inviter, PublicKey publicKey, EncryptedSymmetricKey sharedKey, DocumentId publicProfileId,
        EncryptedContactInfo contactInfo) throws IOException {

        if (sharedKey == null) {
            throw new ValidationException("An accepted contact request must carry a sharedKey.");
        }
        if (publicKey == null) {
            // Without it the inviter could not derive the chat key
            throw new ValidationException("An accepted contact request must carry a publicKey.");
        }

        ContactExchange exchange = contactRepository.getContactExchange(invitee, inviter)
            .filter(e -> e.status() == INVITED)
            .filter(e -> e.invitee().equals(invitee))
            .orElseThrow(() -> new ResourceConflictException("Contact request rejected"));

        ContactExchange accepted = new ContactExchange(
            exchange.inviter(), exchange.invitee(), ACCEPTED, publicKey, exchange.chatId(), sharedKey, publicProfileId,
            contactInfo);
        contactRepository.persist(accepted);
        pushEvent.fireAsync(new PushEvent(exchange.inviter(), new ContactAcceptedPayload()));
    }

    // Leg 3 of the handshake (ADR 0015), called by the inviter once they have created the chat
    // document in their own tree - this closes out the exchange so it stops showing as actionable
    // for either side.
    //
    // We file the invitee's own key entry (from acceptInvitation) under the chat document - that
    // key entry is what grants the invitee the regular "member" role on the chat from then on, see
    // RolesFilter / DocumentRepository.hasDirectGrant. The key write is idempotent for identical
    // content, so a retried confirm is safe.
    public void confirmReceipt(User inviter, User invitee) throws IOException {
        ContactExchange exchange = contactRepository.getContactExchange(inviter, invitee)
            .filter(e -> e.status() == ACCEPTED)
            .filter(e -> e.inviter().equals(inviter))
            .orElseThrow(() -> new ResourceConflictException("Contact request rejected"));

        // Filing a key does not check that the document exists (DocumentRepository.create).
        if (!documentRepository.documentExists(inviter, exchange.chatId())) {
            throw new ResourceConflictException("Chat " + exchange.chatId().id() + " does not exist yet");
        }
        documentRepository.create(inviter, exchange.chatId(),
            new EncryptedSharedKey(invitee, new Kid(invitee.id().id()), exchange.sharedKey()));

        ContactExchange received = new ContactExchange(
            exchange.inviter(), exchange.invitee(), RECEIVED, exchange.publicKey(), exchange.chatId(),
            exchange.sharedKey(), exchange.publicProfileId(), exchange.contactInfo());
        contactRepository.persist(received);
    }

    /**
     * Provisional chat membership (ADR 0015 decision 4): between the invitee accepting and the
     * inviter creating the chat document, the invitee may already read and post the chat's messages.
     * Must be evaluated on every request (never cached) - {@link #declineInvitation} can still end the
     * exchange.
     */
    public boolean isProvisionalChatMember(User owner, DocumentId chatId, User caller) {
        return contactRepository.getContactExchange(owner, caller)
            .filter(e -> e.status() == ACCEPTED)
            .filter(e -> e.inviter().equals(owner))
            .filter(e -> e.invitee().equals(caller))
            .filter(e -> chatId.equals(e.chatId()))
            .isPresent();
    }

    /**
     * Ends the exchange between the two. If the inviter does so, they only withdraw their request: it is
     * removed, and they may invite again - unless it was denied already, which stays that way. If the
     * invitee does so, it is denied, which blocks further requests of the inviter. They can also block
     * a user who has not sent a request yet.
     */
    public void declineInvitation(User user, User contact) throws IOException {
        ContactExchange exchange = contactRepository.getContactExchange(user, contact).orElse(null);
        if (exchange == null) {
            if (!userRepository.isRegistered(contact)) {
                throw new ResourceNotFoundException("Denial refused: unknown user");
            }
            contactRepository.persist(new ContactExchange(contact, user, DENIED, null, null, null, null, null));
        } else if (exchange.status() != DENIED) {
            if (user.equals(exchange.inviter())) {
                withdraw(exchange);
            } else {
                deny(exchange);
            }
        }
    }

    private void withdraw(ContactExchange exchange) {
        contactRepository.delete(exchange.invitee(), exchange.inviter());
        contactRepository.delete(exchange.inviter(), exchange.invitee());
    }

    private void deny(ContactExchange exchange) {
        contactRepository.persist(new ContactExchange(
            exchange.inviter(), exchange.invitee(), DENIED, exchange.publicKey(), exchange.chatId(),
            exchange.sharedKey(), exchange.publicProfileId(), exchange.contactInfo()));
    }
}
