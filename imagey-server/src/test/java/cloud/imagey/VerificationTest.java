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

import static cloud.imagey.domain.user.RegistrationMode.INVITE;
import static cloud.imagey.domain.user.RegistrationMode.OPEN;
import static jakarta.ws.rs.client.ClientBuilder.newClient;
import static jakarta.ws.rs.client.Entity.json;
import static jakarta.ws.rs.core.Response.Status.ACCEPTED;
import static jakarta.ws.rs.core.Response.Status.BAD_REQUEST;
import static jakarta.ws.rs.core.Response.Status.FORBIDDEN;
import static jakarta.ws.rs.core.Response.Status.TOO_MANY_REQUESTS;
import static org.apache.commons.io.FileUtils.copyDirectory;
import static org.apache.commons.io.FileUtils.deleteQuietly;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.io.IOException;

import jakarta.inject.Inject;
import jakarta.json.Json;
import jakarta.ws.rs.core.Response;

import org.apache.meecrowave.Meecrowave;
import org.apache.meecrowave.junit5.MonoMeecrowaveConfig;
import org.apache.meecrowave.testing.ConfigurationInject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.icegreen.greenmail.base.GreenMailOperations;

import cloud.imagey.domain.user.RegistrationSettings;
import cloud.imagey.junit.GreenMail;

// Whom the server mails a login or registration link, and how often: anybody can ask for one.
@GreenMail
@MonoMeecrowaveConfig
public class VerificationTest {

    private static final File TEST_DATA_DIRECTORY = new File("src/test/resources/data");
    private static final String CLIENT = "203.0.113.1";

    @ConfigurationInject
    private static Meecrowave.Builder config;
    @Inject
    @ConfigProperty(name = "root.path")
    private String rootPath;
    @Inject
    @ConfigProperty(name = "verifications.per-hour-and-address")
    private int limitPerAddress;
    @Inject
    @ConfigProperty(name = "verifications.per-hour-and-client")
    private int limitPerClient;
    @Inject
    private RegistrationSettings settings;
    @Inject
    private GreenMailOperations greenMail;

    @BeforeEach
    void initializeState() throws IOException {
        File data = new File(rootPath);
        deleteQuietly(data);
        copyDirectory(TEST_DATA_DIRECTORY, data);
        deleteQuietly(new File(data, UserFactory.JOE_ID.id()));
    }

    @AfterEach
    void restoreMode() {
        settings.useMode(OPEN);
    }

    @Test
    @DisplayName("The answer does not reveal whether there is an account for the address")
    void sameAnswerForEveryAddress() {
        assertThat(verify("mary@imagey.cloud", CLIENT).getStatus()).isEqualTo(ACCEPTED.getStatusCode());
        assertThat(verify("joe@imagey.cloud", CLIENT).getStatus()).isEqualTo(ACCEPTED.getStatusCode());

        assertThat(greenMail.getReceivedMessages()).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", "abc", "a@x", "a b@x.de", "a@x.de, b@x.de", "a@x.de,b", "a,b@x.de", "a@x.de;b@x.de", "Joe <joe@z.de>", "<joe@z.de>",
        "joe@z.de\r\nBcc: a@x.de", "joe@z.de\n", "\"joe\"@z.de", "joe(comment)@z.de", "group:joe@z.de;", "joe\0@z.de"
    })
    @DisplayName("Only a single plain address gets a mail")
    void refusesEverythingButOneAddress(String address) {
        assertThat(verify(address, CLIENT).getStatus()).isEqualTo(BAD_REQUEST.getStatusCode());

        assertThat(greenMail.getReceivedMessages()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"email\":null}"})
    @DisplayName("A request without an address is refused")
    void refusesMissingAddress(String body) {
        assertThat(post(body, CLIENT).getStatus()).isEqualTo(BAD_REQUEST.getStatusCode());
    }

    @Test
    @DisplayName("An address that is too long is refused")
    void refusesLongAddress() {
        assertThat(verify("a".repeat(250) + "@x.de", CLIENT).getStatus()).isEqualTo(BAD_REQUEST.getStatusCode());
    }

    @Test
    @DisplayName("An address gets only a few mails per hour, no matter which client asks and how it is written")
    void limitsMailsPerAddress() {
        for (int i = 0; i < limitPerAddress; i++) {
            assertThat(verify("flooded@imagey.cloud", "203.0.113." + (100 + i)).getStatus()).isEqualTo(ACCEPTED.getStatusCode());
        }

        Response refused = verify("Flooded@imagey.cloud", "203.0.113.99");

        assertThat(refused.getStatus()).isEqualTo(TOO_MANY_REQUESTS.getStatusCode());
        assertThat(refused.getHeaderString("Retry-After")).isNotNull();
        assertThat(greenMail.getReceivedMessages()).hasSize(limitPerAddress);
        assertThat(verify("somebody-else@imagey.cloud", "203.0.113.99").getStatus()).isEqualTo(ACCEPTED.getStatusCode());
    }

    @Test
    @DisplayName("A client can ask only for a limited number of addresses per hour, also if they get no mail")
    void limitsRequestsPerClient() {
        settings.useMode(INVITE);
        for (int i = 0; i < limitPerClient; i++) {
            assertThat(verify("probe" + i + "@imagey.cloud", "203.0.113.200").getStatus()).isEqualTo(FORBIDDEN.getStatusCode());
        }

        assertThat(verify("mary@imagey.cloud", "203.0.113.200").getStatus()).isEqualTo(TOO_MANY_REQUESTS.getStatusCode());
        assertThat(verify("mary@imagey.cloud", "203.0.113.201").getStatus()).isEqualTo(ACCEPTED.getStatusCode());
    }

    private Response verify(String address, String client) {
        return post(Json.createObjectBuilder().add("email", address).build().toString(), client);
    }

    // The test connects from loopback, which is a trusted proxy
    private Response post(String body, String client) {
        return newClient()
            .target("http://localhost:" + config.getHttpPort())
            .path("users/verifications")
            .request().header("Origin", "https://secure-doc.store").header("X-Forwarded-For", client)
            .post(json(body));
    }
}
