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

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import jakarta.inject.Provider;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import cloud.imagey.domain.contact.ContactRepository;
import cloud.imagey.domain.mail.Email;
import cloud.imagey.domain.mail.EmailAction;
import cloud.imagey.domain.mail.EmailBody;
import cloud.imagey.domain.mail.EmailSubject;
import cloud.imagey.domain.mail.EmailTemplate;
import cloud.imagey.domain.mail.MailService;
import cloud.imagey.domain.push.AccountDeletionPayload;
import cloud.imagey.domain.push.PushEvent;
import cloud.imagey.infrastructure.ResourceConflictException;
import cloud.imagey.infrastructure.ResourceForbiddenException;
import cloud.imagey.infrastructure.ResourceNotFoundException;

/**
 * Schedules and cancels the deletion of an account (ADR 0024). While it is scheduled the account is
 * locked: its owner may only look at the status and cancel, and nobody may add to its tree.
 */
@ApplicationScoped
public class AccountService {

    private static final Logger LOG = LogManager.getLogger(AccountService.class);
    // How long the state of an account is remembered. Writes through this instance update it at once.

    private static final int MAX_REMEMBERED = 10_000;

    private final ConcurrentHashMap<String, Cached> states = new ConcurrentHashMap<>();

    @Inject
    private UserRepository userRepository;
    @Inject
    private UserMappingService userMappingService;
    @Inject
    private DeviceRepository deviceRepository;
    @Inject
    private ContactRepository contactRepository;
    @Inject
    private MailService mailService;
    @Inject
    private Event<PushEvent> pushEvent;
    @Inject
    private Provider<DomainName> currentDomain;
    @Inject
    private Clock clock;
    @Inject
    @ConfigProperty(name = "account.deletion.grace-period", defaultValue = "P30D")
    private String gracePeriod;
    @Inject
    @ConfigProperty(name = "account.state-cache.ttl", defaultValue = "PT5S")
    private String stateTtl;
    @Inject
    @ConfigProperty(name = "mail.account-deletion.subject")
    private EmailSubject subject;
    @Inject
    @ConfigProperty(name = "mail.account-deletion.body")
    private EmailBody body;
    @Inject
    @ConfigProperty(name = "mail.account-deletion.action")
    private String action;

    public AccountState state(User user) {
        Cached cached = states.get(user.id().id());
        if (cached != null && Duration.between(cached.readAt(), clock.instant()).compareTo(Duration.parse(stateTtl)) < 0) {
            return cached.state();
        }
        AccountState state = userRepository.findDeletion(user)
            .map(deletion -> deletion.purging() ? AccountState.PURGING : AccountState.DELETION_SCHEDULED)
            .orElse(AccountState.ACTIVE);
        if (states.size() > MAX_REMEMBERED) {
            // Any path segment of an authenticated request can end up here: do not grow without bound.
            states.clear();
        }
        states.put(user.id().id(), new Cached(state, clock.instant()));
        return state;
    }

    /** Forgets what is remembered about the state of accounts (for tests that reset the data). */
    public void clearCache() {
        states.clear();
    }

    public boolean isLocked(User user) {
        return state(user) != AccountState.ACTIVE;
    }

    public Optional<Instant> deleteAfter(User user) {
        return userRepository.findDeletion(user).map(AccountDeletion::deleteAfter);
    }

    /**
     * Locks the account and announces its deletion.
     *
     * @param email only used to find the index entry and to send the info mail; never stored
     * @return when the account will be deleted
     */
    public Instant scheduleDeletion(User user, Email email) {
        String indexKey = userMappingService.findIndexKey(email, user)
            .orElseThrow(() -> new ResourceForbiddenException("The address does not belong to this account"));
        Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        Instant deleteAfter = now.plus(Duration.parse(gracePeriod));
        if (!userRepository.scheduleDeletion(user, new AccountDeletion(now, deleteAfter, indexKey, false))) {
            throw new ResourceConflictException("The deletion is scheduled already");
        }
        states.put(user.id().id(), new Cached(AccountState.DELETION_SCHEDULED, now));
        deviceRepository.loadPushSubscriptions(user).keySet()
            .forEach(deviceId -> deviceRepository.deletePushSubscription(user, deviceId));
        contactRepository.findCounterparts(user)
            .forEach(contact -> pushEvent.fireAsync(new PushEvent(contact, new AccountDeletionPayload())));
        sendInfoMail(email, deleteAfter);
        return deleteAfter;
    }

    public void cancelDeletion(User user) {
        if (!userRepository.cancelDeletion(user)) {
            throw new ResourceNotFoundException("No deletion to cancel");
        }
        states.put(user.id().id(), new Cached(AccountState.ACTIVE, clock.instant()));
    }

    // The mail is the only notice the owner gets; a failure must not undo the lock.
    private void sendInfoMail(Email email, Instant deleteAfter) {
        try {
            DomainName domain = currentDomain.get();
            mailService.send(email, new EmailTemplate(
                new Email("account@" + domain.getHost()),
                domain.getAppName(),
                subject,
                body,
                new EmailAction(action, domain.value())
            ).formatted(domain.getAppName(), LocalDate.ofInstant(deleteAfter, ZoneOffset.UTC)));
        } catch (RuntimeException e) {
            LOG.warn("Could not send the mail about the deletion of an account", e);
        }
    }

    private record Cached(AccountState state, Instant readAt) {
    }
}
