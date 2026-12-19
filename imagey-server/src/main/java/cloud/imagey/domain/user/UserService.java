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

import static cloud.imagey.domain.token.TokenService.ONE_DAY;

import java.io.IOException;
import java.util.List;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.validation.ValidationException;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import cloud.imagey.domain.document.DocumentId;
import cloud.imagey.domain.document.DocumentRepository;
import cloud.imagey.domain.encryption.EncryptedContent;
import cloud.imagey.domain.encryption.EncryptedSharedKey;
import cloud.imagey.domain.encryption.PrivateKeyMetadata;
import cloud.imagey.domain.mail.Email;
import cloud.imagey.domain.mail.EmailAction;
import cloud.imagey.domain.mail.EmailBody;
import cloud.imagey.domain.mail.EmailSubject;
import cloud.imagey.domain.mail.EmailTemplate;
import cloud.imagey.domain.mail.MailService;
import cloud.imagey.domain.token.Kid;
import cloud.imagey.domain.token.Token;
import cloud.imagey.domain.token.TokenService;
import cloud.imagey.infrastructure.ResourceConflictException;
import cloud.imagey.infrastructure.ResourceForbiddenException;

@ApplicationScoped
public class UserService {

    private static final Logger LOG = LogManager.getLogger(UserService.class);
    @Inject
    private TokenService tokenService;
    @Inject
    private MailService mailService;
    @Inject
    private UserRepository userRepository;
    @Inject
    private UserMappingService userMappingService;
    @Inject
    private DeviceRepository deviceRepository;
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
    @ConfigProperty(name = "mail.login.subject")
    private EmailSubject loginSubject;
    @Inject
    @ConfigProperty(name = "mail.login.body")
    private EmailBody loginBody;
    @Inject
    @ConfigProperty(name = "mail.login.action")
    private String loginAction;
    @Inject
    @ConfigProperty(name = "mail.registration.subject")
    private EmailSubject registrationSubject;
    @Inject
    @ConfigProperty(name = "mail.registration.body")
    private EmailBody registrationBody;
    @Inject
    @ConfigProperty(name = "mail.registration.action")
    private String registrationAction;

    public AuthenticationStatus startAuthenticationProcess(Email email) {
        LOG.info("authentiation starting...");
        DomainName domain = currentDomain.get();
        if (!allowedUrls.contains(domain)) {
            throw new ValidationException("Invalid client URL: " + domain.value());
        }

        boolean registered = userMappingService.findUserId(email)
            .map(User::new)
            .filter(userRepository::isRegistered)
            .isPresent();
        if (registered) {
            LOG.info("User exists");
            Token token = tokenService.generateLoginToken(email, ONE_DAY);
            String link = domain.value() + "/authentications/" + token.token();
            mailService.send(email, new EmailTemplate(
                new Email("login@" + domain.getHost()),
                domain.getAppName(),
                loginSubject,
                loginBody,
                new EmailAction(loginAction, link)
            ).formatted(domain.getAppName()));
            return AuthenticationStatus.AUTHENTICATION_STARTED;
        } else {
            if (!registrationSettings.allowsSelfRegistration()) {
                LOG.info("User does not exist and self-registration is off");
                throw new ResourceForbiddenException("Registration is not possible on this server");
            }
            LOG.info("User does not exist, starting registration...");
            Token token = tokenService.generateRegistrationToken(email, ONE_DAY);
            String link = domain.value() + "/registrations/" + token.token();
            mailService.send(email, new EmailTemplate(
                new Email("verification@" + domain.getHost()),
                domain.getAppName(),
                registrationSubject,
                registrationBody,
                new EmailAction(registrationAction, link)
            ).formatted(domain.getAppName()));
            return AuthenticationStatus.REGISTRATION_STARTED;
        }
    }

    public void create(User user) {
        // Was an exists()-then-persist() check: non-atomic, and a real problem now that
        // registration can run concurrently across instances (ADR 0011) - two callers racing
        // RegistrationFilter for the same address both resolve the identical winning userId from
        // UserMappingService#registerUser and can both reach create() for it at once. Rely on
        // persist()'s own atomic create-only write instead and treat the conflict it reports as
        // success: the desired end state (the account marker exists) already holds, whether that is
        // because a concurrent racer just won, or because ContactRepository#persist already touched
        // this account's tree for a pending invitation.
        try {
            userRepository.persist(user);
        } catch (ResourceConflictException e) {
            LOG.info("Account {} already exists, nothing to do.", user.id().id());
        }
    }

    public void register(UserRegistration registration) throws IOException {
        User user = new User(registration.userId());
        userRepository.storePublicKey(user, new Kid("0"), registration.mainPublicKey());
        deviceRepository.storeDevicePublicKey(user, registration.deviceId(), registration.devicePublicKey());
        deviceRepository.storeEncryptedPrivateKey(
            user,
            registration.deviceId(),
            new PrivateKeyMetadata(new Kid("0"), registration.deviceId(), registration.encryptedPrivateKey()));
        // Optional: a client from before ADR 0017 (e.g. a PWA still served by an old service worker)
        // registers without it; the device is then listed by its id.
        if (registration.deviceInfo() != null) {
            deviceRepository.storeDeviceInfo(user, registration.deviceId(), registration.deviceInfo());
        }

        // Settings always lives under the user's own userId as document id (see DocumentResource
        // path conventions elsewhere); documentList/chatList/profile get their ids from the client
        // (see AuthenticationService.ts), which generates them up front so it can wire up
        // cross-references before the account exists server-side.
        persistDocument(user, new DocumentId(user.id().id()), registration.settings(), registration.settingsSharedKey());
        persistDocument(user, registration.documentListId(), registration.documentList(), registration.documentListSharedKey());
        persistDocument(user, registration.chatListId(), registration.chatList(), registration.chatListSharedKey());
        persistDocument(user, registration.profileId(), registration.profile(), registration.profileSharedKey());
    }

    // The key's own kid (chosen by the client - "0" for settings, the user's own userId for
    // documentList/chatList/profile, see AuthenticationRepository.ts) is used as-is as the lookup
    // file name, matching how DocumentRepository.findDocumentKey/persist are keyed everywhere else.
    private void persistDocument(User user, DocumentId documentId, EncryptedContent metadata, EncryptedSharedKey key) {
        documentRepository.persist(user, documentId, metadata);
        documentRepository.create(user, documentId, key);
    }

    public enum AuthenticationStatus {
        REGISTRATION_STARTED, AUTHENTICATION_STARTED
    }
}
