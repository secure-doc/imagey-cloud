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
package cloud.imagey;

import static cloud.imagey.domain.token.TokenService.ONE_HOUR;
import static cloud.imagey.domain.user.RegistrationMode.CLOSED;
import static cloud.imagey.domain.user.RegistrationMode.INVITE;
import static cloud.imagey.domain.user.RegistrationMode.OPEN;
import static jakarta.ws.rs.client.ClientBuilder.newClient;
import static jakarta.ws.rs.client.Entity.json;
import static jakarta.ws.rs.core.Response.Status.ACCEPTED;
import static jakarta.ws.rs.core.Response.Status.CREATED;
import static jakarta.ws.rs.core.Response.Status.FORBIDDEN;
import static jakarta.ws.rs.core.Response.Status.FOUND;
import static jakarta.ws.rs.core.Response.Status.NO_CONTENT;
import static jakarta.ws.rs.core.Response.Status.SEE_OTHER;
import static java.lang.Integer.MAX_VALUE;
import static org.apache.commons.io.FileUtils.copyDirectory;
import static org.apache.commons.io.FileUtils.deleteQuietly;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.File;
import java.io.IOException;

import jakarta.inject.Inject;
import jakarta.mail.MessagingException;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.Form;
import jakarta.ws.rs.core.Response;

import org.apache.meecrowave.Meecrowave;
import org.apache.meecrowave.junit5.MonoMeecrowaveConfig;
import org.apache.meecrowave.testing.ConfigurationInject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.icegreen.greenmail.base.GreenMailOperations;

import cloud.imagey.domain.mail.Email;
import cloud.imagey.domain.token.TokenService;
import cloud.imagey.domain.user.RegistrationMode;
import cloud.imagey.domain.user.RegistrationSettings;
import cloud.imagey.domain.user.UserMappingService;
import cloud.imagey.junit.GreenMail;

// registration.mode (see RegistrationSettings): who may create an account. The default of the test
// configuration is "open"; every test switches the running server and restores that afterwards.
@GreenMail
@MonoMeecrowaveConfig
public class RegistrationModeTest {

    private static final File TEST_DATA_DIRECTORY = new File("src/test/resources/data");
    private static final String PUBLIC_KEY = "{\"crv\": \"P-256\", \"ext\": true, \"key_ops\": [], \"kty\": \"EC\","
        + " \"x\": \"O1aGIpmfLo-SOJDBwBW1zyKJDUdIxpmYjg-vC8UTim4\", \"y\": \"ySJAF_0XeBWOrL-jboQvxy644ViTd0FDgp-pSCP3ONU\"}";

    @ConfigurationInject
    private static Meecrowave.Builder config;
    @Inject
    @ConfigProperty(name = "root.path")
    private String rootPath;
    @Inject
    private TokenService tokenService;
    @Inject
    private RegistrationSettings settings;
    @Inject
    private UserMappingService userMappingService;
    @Inject
    private GreenMailOperations greenMail;

    @BeforeEach
    void initializeState() throws IOException {
        File data = new File(rootPath);
        deleteQuietly(data);
        copyDirectory(TEST_DATA_DIRECTORY, data);
        deleteQuietly(new File(data, UserFactory.JOE_ID.id()));
        deleteQuietly(new File(data, UserFactory.MARY_ID.id() + "/contact-requests"));
        deleteQuietly(new File(data, UserFactory.LAURA_ID.id() + "/contact-requests"));
    }

    @AfterEach
    void restoreMode() {
        settings.useMode(OPEN);
    }

    @Test
    @DisplayName("The modes know what they allow")
    void modes() {
        assertThat(OPEN.allowsSelfRegistration()).isTrue();
        assertThat(INVITE.allowsSelfRegistration()).isFalse();
        assertThat(CLOSED.allowsSelfRegistration()).isFalse();
        assertThat(OPEN.allowsInvitations()).isTrue();
        assertThat(INVITE.allowsInvitations()).isTrue();
        assertThat(CLOSED.allowsInvitations()).isFalse();
    }

    @Test
    @DisplayName("The mode is parsed in any letter case; an unknown value is an error")
    void parsing() {
        assertThat(RegistrationMode.parse("open")).isEqualTo(OPEN);
        assertThat(RegistrationMode.parse(" Invite ")).isEqualTo(INVITE);
        assertThat(RegistrationMode.parse("CLOSED")).isEqualTo(CLOSED);
        assertThatThrownBy(() -> RegistrationMode.parse("maybe"))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("registration.mode");
        assertThat(settings.mode()).isEqualTo(OPEN);
    }

    @Test
    @DisplayName("open: an unknown address gets a registration mail")
    void openRegistersUnknownAddress() {
        Response response = verify("joe@imagey.cloud");

        assertThat(response.getStatus()).isEqualTo(ACCEPTED.getStatusCode());
        assertThat(greenMail.getReceivedMessages()).hasSize(1);
    }

    @Test
    @DisplayName("invite and closed: an unknown address gets 403 and no mail")
    void unknownAddressIsRefused() {
        for (RegistrationMode mode : new RegistrationMode[] {INVITE, CLOSED}) {
            settings.useMode(mode);

            Response response = verify("joe@imagey.cloud");

            assertThat(response.getStatus()).as(mode.name()).isEqualTo(FORBIDDEN.getStatusCode());
        }
        assertThat(greenMail.getReceivedMessages()).isEmpty();
    }

    @Test
    @DisplayName("invite and closed: a registered user still gets a login mail")
    void knownAddressStillSignsIn() {
        for (RegistrationMode mode : new RegistrationMode[] {INVITE, CLOSED}) {
            settings.useMode(mode);

            Response response = verify("mary@imagey.cloud");

            assertThat(response.getStatus()).as(mode.name()).isEqualTo(ACCEPTED.getStatusCode());
        }
        assertThat(greenMail.getReceivedMessages()).hasSize(2);
    }

    @Test
    @DisplayName("A registration link issued earlier stops working as soon as self-registration is off")
    void registrationLinkIsCheckedOnRedemption() {
        String token = tokenService.generateRegistrationToken(new Email("joe@imagey.cloud"), MAX_VALUE).token();
        settings.useMode(INVITE);

        Response response = get("registrations/" + token);

        assertThat(response.getStatus()).isEqualTo(FOUND.getStatusCode());
        assertThat(response.getLocation().toString()).isEqualTo("/join#error=registration-closed");
        assertThat(response.getHeaderString("Set-Cookie")).isNull();
        assertThat(new File(rootPath, UserFactory.JOE_ID.id())).doesNotExist();
    }

    @Test
    @DisplayName("An invalid registration token is still refused with 403")
    void invalidRegistrationToken() {
        assertThat(get("registrations/garbage").getStatus()).isEqualTo(FORBIDDEN.getStatusCode());
    }

    @Test
    @DisplayName("invite: an invitation still creates the account")
    void inviteModeAcceptsInvitations() {
        settings.useMode(INVITE);
        String token = tokenService.generateInvitationToken(new Email("joe@imagey.cloud"), MAX_VALUE).token();

        Response opened = get("invitations/" + token + "?invited-by=" + UserFactory.MARY_ID.id());
        Response registered = newClient()
            .target("http://localhost:" + config.getHttpPort() + "/invitations/" + token + "/registration")
            .request().header("Origin", "https://secure-doc.store")
            .post(Entity.form(new Form("invited-by", UserFactory.MARY_ID.id())));

        assertThat(opened.getStatus()).isEqualTo(FOUND.getStatusCode());
        assertThat(registered.getStatus()).isEqualTo(SEE_OTHER.getStatusCode());
        assertThat(new File(rootPath, UserFactory.JOE_ID.id())).exists();
    }

    @Test
    @DisplayName("closed: an invitation link issued earlier stops working, both routes")
    void closedRefusesIssuedInvitations() {
        String token = tokenService.generateInvitationToken(new Email("joe@imagey.cloud"), MAX_VALUE).token();
        settings.useMode(CLOSED);

        Response opened = get("invitations/" + token + "?invited-by=" + UserFactory.MARY_ID.id());
        Response registered = newClient()
            .target("http://localhost:" + config.getHttpPort() + "/invitations/" + token + "/registration")
            .request().header("Origin", "https://secure-doc.store")
            .post(Entity.form(new Form("invited-by", UserFactory.MARY_ID.id())));

        assertThat(opened.getStatus()).isEqualTo(FOUND.getStatusCode());
        assertThat(opened.getLocation().toString()).isEqualTo("/join#error=invitations-closed");
        assertThat(registered.getStatus()).isEqualTo(SEE_OTHER.getStatusCode());
        assertThat(registered.getLocation().toString()).isEqualTo("/join#error=invitations-closed");
        assertThat(registered.getHeaderString("Set-Cookie")).isNull();
        assertThat(new File(rootPath, UserFactory.JOE_ID.id())).doesNotExist();
    }

    @Test
    @DisplayName("closed: inviting an unknown address gives 403, no mail and no entry; a known user can still be invited")
    void closedRefusesInvitingUnknownAddress() {
        settings.useMode(CLOSED);

        Response unknown = invite("luise@imagey.cloud");
        Response known = invite("laura@imagey.cloud");

        assertThat(unknown.getStatus()).isEqualTo(FORBIDDEN.getStatusCode());
        assertThat(greenMail.getReceivedMessages()).isEmpty();
        assertThat(userMappingService.findUserId(new Email("luise@imagey.cloud"))).as("no userId minted").isEmpty();
        assertThat(known.getStatus()).isEqualTo(CREATED.getStatusCode());
    }

    @Test
    @DisplayName("invite: inviting an unknown address sends the invitation mail")
    void inviteModeInvitesUnknownAddress() {
        settings.useMode(INVITE);

        Response response = invite("luise@imagey.cloud");

        assertThat(response.getStatus()).isEqualTo(CREATED.getStatusCode());
        assertThat(greenMail.getReceivedMessages()).hasSize(1);
    }

    @Test
    @DisplayName("invite: inviting somebody again who has not registered yet sends another invitation mail")
    void inviteAgainBeforeRegistration() throws MessagingException {
        settings.useMode(INVITE);
        invite("luise@imagey.cloud");

        Response again = invite("luise@imagey.cloud");

        assertThat(again.getStatus()).isEqualTo(NO_CONTENT.getStatusCode());
        assertThat(greenMail.getReceivedMessages()).hasSize(2);
        assertThat(greenMail.getReceivedMessages()[1].getAllRecipients()).extracting(Object::toString)
            .containsExactly("luise@imagey.cloud");
    }

    @Test
    @DisplayName("closed: a pending invitation is not sent again, because its link would not work")
    void closedRefusesInvitingAgain() {
        settings.useMode(INVITE);
        invite("luise@imagey.cloud");
        settings.useMode(CLOSED);

        Response again = invite("luise@imagey.cloud");

        assertThat(again.getStatus()).isEqualTo(FORBIDDEN.getStatusCode());
        assertThat(greenMail.getReceivedMessages()).hasSize(1);
    }

    private Response verify(String email) {
        return newClient()
            .target("http://localhost:" + config.getHttpPort())
            .path("users/verifications")
            .request().header("Origin", "https://secure-doc.store")
            .post(json("{\"email\":\"" + email + "\"}"));
    }

    private Response get(String path) {
        return newClient()
            .target("http://localhost:" + config.getHttpPort() + "/" + path)
            .request().header("Origin", "https://secure-doc.store")
            .property("jersey.config.client.followRedirects", false)
            .get();
    }

    private Response invite(String invitee) {
        Cookie marysToken = new Cookie.Builder("token")
            .value(tokenService.generateAuthenticationToken(UserFactory.mary(), ONE_HOUR).token())
            .build();
        return newClient()
            .target("http://localhost:" + config.getHttpPort())
            .path("users/" + UserFactory.MARY_ID.id() + "/contact-requests")
            .request().header("Origin", "https://secure-doc.store")
            .cookie(marysToken)
            .post(json("{\"invitee\": \"" + invitee + "\", \"inviterEmail\": \"mary@imagey.cloud\","
                + " \"publicKey\": " + PUBLIC_KEY + ", \"chatId\": \"chat-mode-" + invitee.hashCode() + "\","
                + " \"contactInfo\": \"ZW5jcnlwdGVkLWNvbnRhY3QtaW5mbw==\"}"));
    }
}
