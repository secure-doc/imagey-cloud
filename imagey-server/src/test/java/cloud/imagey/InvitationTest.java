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
import static jakarta.ws.rs.client.ClientBuilder.newClient;
import static jakarta.ws.rs.client.Entity.json;
import static jakarta.ws.rs.core.Response.Status.FOUND;
import static jakarta.ws.rs.core.Response.Status.SEE_OTHER;
import static org.apache.commons.io.FileUtils.copyDirectory;
import static org.apache.commons.io.FileUtils.forceDelete;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import jakarta.inject.Inject;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.Form;
import jakarta.ws.rs.core.Response;

import org.apache.meecrowave.Meecrowave;
import org.apache.meecrowave.junit5.MonoMeecrowaveConfig;
import org.apache.meecrowave.testing.ConfigurationInject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.icegreen.greenmail.base.GreenMailOperations;

import cloud.imagey.domain.mail.Email;
import cloud.imagey.domain.token.DecodedToken;
import cloud.imagey.domain.token.Token;
import cloud.imagey.domain.token.TokenService;
import cloud.imagey.domain.user.User;
import cloud.imagey.domain.user.UserMappingService;
import cloud.imagey.junit.GreenMail;

@GreenMail
@MonoMeecrowaveConfig
public class InvitationTest {

    private static final File TEST_DATA_DIRECTORY = new File("src/test/resources/data");
    @ConfigurationInject
    private static Meecrowave.Builder config;
    @Inject
    @ConfigProperty(name = "root.path")
    private String rootPath;
    @Inject
    private TokenService tokenService;
    @Inject
    private UserMappingService userMappingService;
    @Inject
    private GreenMailOperations greenMail;
    private Cookie marysToken;

    @BeforeEach
    void initializeTestData() throws IOException {
        File data = new File(rootPath);
        if (data.exists()) {
            forceDelete(data);
        }
        copyDirectory(TEST_DATA_DIRECTORY, data);
        marysToken = new Cookie.Builder("token")
            .value(tokenService.generateAuthenticationToken(UserFactory.mary(), ONE_HOUR).token())
            .build();
    }

    @Test
    @DisplayName("Invitation mail names the inviter and escapes markup in the inviter's address")
    public void invitationMailEscapesInviter() throws IOException, MessagingException {
        // Given: only the owner of an address may invite with it
        User inviter = new User(userMappingService.registerUser(new Email("<b>mary</b>@imagey.cloud")));
        Cookie token = new Cookie.Builder("token")
            .value(tokenService.generateAuthenticationToken(inviter, ONE_HOUR).token())
            .build();

        // When
        newClient()
            .target("http://localhost:" + config.getHttpPort())
            .path("users/" + inviter.id().id() + "/contact-requests")
            .request()
            .header("Origin", "https://imagey.cloud")
            .cookie(token)
            .post(json("""
                {
                    "invitee": "luise@imagey.cloud",
                    "inviterEmail": "<b>mary</b>@imagey.cloud",
                    "publicKey": {
                        "crv": "P-256", "ext": true, "key_ops": [], "kty": "EC",
                        "x": "O1aGIpmfLo-SOJDBwBW1zyKJDUdIxpmYjg-vC8UTim4",
                        "y": "ySJAF_0XeBWOrL-jboQvxy644ViTd0FDgp-pSCP3ONU"
                    },
                    "chatId": "chat-mary-luise"
                }
            """));

        // Then
        MimeMessage[] receivedMessages = greenMail.getReceivedMessages();
        assertThat(receivedMessages).hasSize(1);
        assertThat(receivedMessages[0].getSubject()).isEqualTo("You are invited to Imagey");
        MimeMultipart content = (MimeMultipart)receivedMessages[0].getContent();
        assertThat(content.getBodyPart(0).getContent().toString())
            .contains("<b>mary</b>@imagey.cloud invited you to Imagey");
        assertThat(content.getBodyPart(1).getContent().toString())
            .contains("<strong>&lt;b&gt;mary&lt;/b&gt;@imagey.cloud</strong> invited you to Imagey")
            .contains(">Accept invitation</a>");
    }

    @Test
    @DisplayName("Invitation mail of an inviter whose client does not know their address")
    public void invitationMailWithoutInviterAddress() throws IOException, MessagingException {
        newClient()
            .target("http://localhost:" + config.getHttpPort())
            .path("users/" + UserFactory.MARY_ID.id() + "/contact-requests")
            .request()
            .header("Origin", "https://imagey.cloud")
            .cookie(marysToken)
            .post(json("{\"invitee\": \"luise@imagey.cloud\", \"inviterEmail\": \"\", \"chatId\": \"chat-mary-luise\"}"));

        MimeMultipart content = (MimeMultipart)greenMail.getReceivedMessages()[0].getContent();
        assertThat(content.getBodyPart(0).getContent().toString()).contains("Someone invited you to Imagey");
    }

    @Test
    @DisplayName("Invitation of new user")
    public void invitationOfNewUser() throws IOException, MessagingException {
        // Given
        newClient()
            .target("http://localhost:" + config.getHttpPort())
            .path("users/" + UserFactory.MARY_ID.id() + "/contact-requests")
            .request()
            .header("Origin", "https://secure-doc.store")
            .cookie(marysToken)
            .post(json("""
                {
                    "invitee": "luise@imagey.cloud",
                    "inviterEmail": "mary@imagey.cloud",
                    "publicKey": {
                        "crv": "P-256", "ext": true, "key_ops": [], "kty": "EC",
                        "x": "O1aGIpmfLo-SOJDBwBW1zyKJDUdIxpmYjg-vC8UTim4",
                        "y": "ySJAF_0XeBWOrL-jboQvxy644ViTd0FDgp-pSCP3ONU"
                    },
                    "chatId": "chat-mary-luise"
                }
            """));

        MimeMessage[] receivedMessages = greenMail.getReceivedMessages();
        assertThat(receivedMessages).hasSize(1);

        String[] usersBefore = new File(rootPath).list();

        // When: opening the link only leads to the choice page
        String link = extractLink(receivedMessages[0]);
        Response opened = newClient()
            .target(link)
            .request()
            .header("Origin", "https://secure-doc.store")
            .get();

        // Then: no account, no cookie - and the token travels in the fragment
        assertThat(opened.getStatus()).isEqualTo(FOUND.getStatusCode());
        assertThat(opened.getHeaderString("Set-Cookie")).isNull();
        URI choice = opened.getLocation();
        assertThat(choice.getPath()).isEqualTo("/join");
        assertThat(choice.getQuery()).isNull();
        Map<String, String> fragment = parseQuery(choice.getRawFragment());
        assertThat(fragment.keySet()).containsExactlyInAnyOrder("token", "invited-by");
        assertThat(fragment).containsEntry("invited-by", UserFactory.MARY_ID.id());
        assertThat(tokenService.decode(new Token(fragment.get("token")))).isPresent();
        assertThat(new File(rootPath).list()).as("no account created by opening the link")
            .containsExactlyInAnyOrder(usersBefore);

        // When: the invitee chooses to register here
        Response response = newClient()
            .target(link.substring(0, link.indexOf('?')) + "/registration")
            .request()
            .header("Origin", "https://secure-doc.store")
            .post(Entity.form(new Form("invited-by", UserFactory.MARY_ID.id())));

        // Then
        assertThat(response.getStatus()).isEqualTo(SEE_OTHER.getStatusCode());
        String cookie = response.getHeaderString("Set-Cookie");
        String token = cookie.substring(0, cookie.indexOf(';'));
        String tokenKey = token.substring(0, token.indexOf('='));
        String tokenValue = token.substring(tokenKey.length() + 1);
        assertThat(tokenKey.trim()).isEqualToIgnoringCase("token");
        Optional<DecodedToken> decodedToken = tokenService.decode(new Token(tokenValue));
        // The session cookie now carries the invitee's freshly minted userId, not their email.
        assertThat(decodedToken).get().extracting(t -> t.jwt().getSubject()).asString()
            .isNotEqualTo("luise@imagey.cloud");
        URI location = response.getLocation();
        assertThat(location).isNotNull();
        String query = location.getQuery();
        // The inviter's public main key does NOT travel in the link (that would land in browser
        // history / access logs). The invitee reads it off its own persisted contact-request
        // entry when it accepts the request during registration.
        Map<String, String> params = parseQuery(query);
        assertThat(params).doesNotContainKey("inviterPublicKey");
        assertThat(params).containsEntry("email", "luise@imagey.cloud");
        assertThat(params).containsEntry("inviter", UserFactory.MARY_ID.id());
        assertThat(params).containsEntry("userId", decodedToken.get().jwt().getSubject());
        assertThat(params.keySet()).containsExactlyInAnyOrder("email", "userId", "inviter");
    }

    private Map<String, String> parseQuery(String query) {
        Map<String, String> params = new LinkedHashMap<>();
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            String key = eq < 0 ? pair : pair.substring(0, eq);
            String value = eq < 0 ? "" : pair.substring(eq + 1);
            params.put(key, URLDecoder.decode(value, StandardCharsets.UTF_8));
        }
        return params;
    }

    @Test
    @DisplayName("Invitation with invalid token fails")
    public void invalidInvitationTokenFails() throws IOException {
        // Given
        String invalidToken = "invalid.token.value";

        // When
        Response response = newClient()
            .target("http://localhost:" + config.getHttpPort() + "/invitations/" + invalidToken)
            .request()
            .header("Origin", "https://secure-doc.store")
            .get();

        // Then
        assertThat(response.getStatus()).isEqualTo(jakarta.ws.rs.core.Response.Status.FORBIDDEN.getStatusCode());
    }

    @Test
    @DisplayName("Invitation with a valid token of the wrong type fails")
    public void wrongTypeInvitationTokenFails() {
        Token wrongToken = tokenService.generateRegistrationToken(new Email("luise@imagey.cloud"), ONE_HOUR);

        String url = "http://localhost:" + config.getHttpPort() + "/invitations/" + wrongToken.token()
            + "?invited-by=" + UserFactory.MARY_ID.id();
        Response response = newClient()
            .target(url)
            .request()
            .header("Origin", "https://secure-doc.store")
            .get();

        assertThat(response.getStatus()).isEqualTo(jakarta.ws.rs.core.Response.Status.FORBIDDEN.getStatusCode());
    }


    @Test
    @DisplayName("The redirect into the app encodes address and inviter")
    public void redirectIsEncoded() {
        Token token = tokenService.generateInvitationToken(new Email("anna+test@x.de"), ONE_HOUR);

        Response response = newClient()
            .target("http://localhost:" + config.getHttpPort() + "/invitations/" + token.token() + "/registration")
            .request()
            .post(Entity.form(new Form("invited-by", "x&email=evil#")));

        assertThat(response.getStatus()).isEqualTo(SEE_OTHER.getStatusCode());
        String raw = response.getLocation().getRawQuery();
        assertThat(raw).contains("email=anna%2Btest%40x.de").contains("inviter=x%26email%3Devil%23");
        assertThat(parseQuery(raw)).containsEntry("email", "anna+test@x.de").containsEntry("inviter", "x&email=evil#");
    }

    @Test
    @DisplayName("Registration with an invalid token fails")
    public void registrationWithInvalidTokenFails() {
        Response response = newClient()
            .target("http://localhost:" + config.getHttpPort() + "/invitations/invalid.token.value/registration")
            .request()
            .post(Entity.form(new Form("invited-by", UserFactory.MARY_ID.id())));

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getHeaderString("Set-Cookie")).isNull();
    }

    @Test
    @DisplayName("Invitation endpoints accept only their own method and known paths")
    public void methodsAndPaths() {
        Token token = tokenService.generateInvitationToken(new Email("luise@imagey.cloud"), ONE_HOUR);
        String base = "http://localhost:" + config.getHttpPort() + "/invitations/" + token.token();

        assertThat(newClient().target(base).queryParam("invited-by", "x").request().post(Entity.form(new Form())).getStatus())
            .isEqualTo(405);
        assertThat(newClient().target(base + "/registration").request().get().getStatus()).isEqualTo(405);
        assertThat(newClient().target(base + "/other").request().get().getStatus()).isEqualTo(404);
        assertThat(newClient().target(base).request().get().getStatus()).as("invited-by missing").isEqualTo(400);
    }

    private String extractLink(MimeMessage message) throws IOException, MessagingException {
        String registrationMail = ((MimeMultipart)message.getContent()).getBodyPart(1).getContent().toString();
        int startIndex = registrationMail.indexOf("href=\"") + "href=\"".length();
        int endIndex = registrationMail.indexOf('"', startIndex);
        return registrationMail.substring(startIndex, endIndex)
            .replace("https://secure-doc.store", "http://localhost:" + config.getHttpPort());
    }
}
