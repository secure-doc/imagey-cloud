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

import static jakarta.ws.rs.client.ClientBuilder.newClient;
import static jakarta.ws.rs.client.Entity.json;
import static org.apache.logging.log4j.Level.INFO;
import static org.apache.logging.log4j.Level.WARN;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import jakarta.inject.Inject;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.Response;

import org.apache.commons.io.FileUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.apache.meecrowave.Meecrowave;
import org.apache.meecrowave.junit5.MonoMeecrowaveConfig;
import org.apache.meecrowave.testing.ConfigurationInject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;

import cloud.imagey.ForeignServer;
import cloud.imagey.application.authentication.RegistrationFilter;
import cloud.imagey.application.infrastructure.RequestIdFilter;
import cloud.imagey.application.infrastructure.ResourceForbiddenExceptionMapper;
import cloud.imagey.application.infrastructure.ResourceNotFoundExceptionMapper;
import cloud.imagey.application.infrastructure.ValidationExceptionMapper;
import cloud.imagey.domain.authentication.ChallengeService;
import cloud.imagey.domain.authentication.ChallengeSignature;
import cloud.imagey.domain.federation.FederationKeyResolver;
import cloud.imagey.domain.token.TokenService;
import cloud.imagey.domain.user.User;
import cloud.imagey.domain.user.UserId;
import cloud.imagey.infrastructure.federation.HttpFederationKeyFetcher;

@MonoMeecrowaveConfig
public class RequestLoggingTest {

    private static final String USER = "logging-test-user";
    private static final String DEVICE = "logging-test-device";
    private static final List<Class<?>> OTHERS =
        List.of(
        FederationResource.class, FederationUserResource.class, ResourceForbiddenExceptionMapper.class,
        ResourceNotFoundExceptionMapper.class, FederationKeyResolver.class, HttpFederationKeyFetcher.class);

    @ConfigurationInject
    private static Meecrowave.Builder config;

    @Inject
    @ConfigProperty(name = "root.path")
    private String rootPath;

    @Inject
    private TokenService tokenService;

    private final RecordingAppender appender = new RecordingAppender();

    @BeforeEach
    void registerDeviceAndRecordLogs() throws Exception {
        File publicKeys = new File(userData(), "devices/" + DEVICE + "/public-keys");
        publicKeys.mkdirs();
        Files.writeString(new File(userData(), "account.json").toPath(), "{}");
        Files.writeString(
            new File(publicKeys, "0.json").toPath(),
            new ECKeyGenerator(Curve.P_256).generate().toPublicJWK().toJSONString());

        appender.start();
        logger(ChallengeService.class).addAppender(appender);
        logger(RegistrationFilter.class).addAppender(appender);
        OTHERS.forEach(type -> logger(type).addAppender(appender));
    }

    @AfterEach
    void cleanUp() throws Exception {
        logger(ChallengeService.class).removeAppender(appender);
        logger(RegistrationFilter.class).removeAppender(appender);
        OTHERS.forEach(type -> logger(type).removeAppender(appender));
        logger(ValidationExceptionMapper.class).removeAppender(appender);
        FileUtils.deleteDirectory(userData());
    }

    @Test
    @DisplayName("A refused challenge is logged without the unchecked device id")
    void refusedChallengeHidesUncheckedId() {
        post("users/" + USER + "/devices/made-up-device/challenges", json(""));

        LogEvent event = appender.onlyEvent();
        assertThat(event.getLevel()).isEqualTo(INFO);
        assertThat(message(event)).contains("unknown device").doesNotContain("made-up-device");
    }

    @Test
    @DisplayName("A wrong answer is logged with the device, but neither with the user nor with the answer")
    void wrongAnswerNamesOnlyTheDevice() {
        String answer = "aW52YWxpZC1zaWduYXR1cmU=";
        post("users/" + USER + "/devices/" + DEVICE + "/challenges", json(""));
        post("users/" + USER + "/devices/" + DEVICE + "/authentications", json(new ChallengeSignature(answer)));

        LogEvent event = appender.onlyEvent();
        assertThat(event.getLevel()).isEqualTo(WARN);
        assertThat(message(event)).contains(DEVICE).doesNotContain(USER).doesNotContain(answer);
    }

    @Test
    @DisplayName("A refused assertion is logged without the server and the address the caller names")
    void refusedAssertionHidesUncheckedDomain() {
        postAssertion(ForeignServer.assertion(claims -> claims.subject("bob@gmail.com").issuer("made-up.example")));

        assertThat(appender.events).isNotEmpty();
        assertThat(appender.events).extracting(RequestLoggingTest::message)
            .noneSatisfy(message -> assertThat(message).containsAnyOf("made-up", "bob"));
    }

    @Test
    @DisplayName("A forged signature of an assertion is a warning")
    void forgedAssertionIsAWarning() {
        postAssertion(ForeignServer.sign(
            ForeignServer.defaults().subject("bob@gmail.com").build(),
            ForeignServer.header(ForeignServer.publicKey()),
            ForeignServer.generate()));

        LogEvent event = appender.onlyEvent();
        assertThat(event.getLevel()).isEqualTo(WARN);
        assertThat(message(event)).contains("signature invalid");
    }

    @Test
    @DisplayName("The refusal to vouch for a user names the reason, but neither the server nor the address")
    void refusedVouchingNamesTheReason() {
        String token = tokenService.generateAuthenticationToken(new User(new UserId(USER)), TokenService.ONE_HOUR).token();

        newClient().target("http://localhost:" + config.getHttpPort()).path("users/" + USER + "/federation-assertions")
            .request().header("Origin", "https://secure-doc.store").cookie("token", token)
            .post(json("{\"aud\":\"made-up.example\",\"email\":\"bob@gmail.com\"}")).close();

        LogEvent event = appender.onlyEvent();
        assertThat(event.getLevel()).isEqualTo(INFO);
        assertThat(message(event)).contains("address does not belong to the user").doesNotContain("made-up").doesNotContain("bob");
    }

    @Test
    @DisplayName("A message to an unknown chat is logged without the chat and its owner")
    void messageToUnknownChat() {
        String token = tokenService.generateAuthenticationToken(new User(new UserId(USER)), TokenService.ONE_HOUR).token();

        newClient().target("http://localhost:" + config.getHttpPort()).path("users/" + USER + "/documents/made-up/messages")
            .request().cookie("token", token).post(Entity.text("content")).close();

        LogEvent event = appender.onlyEvent();
        assertThat(event.getLevel()).isEqualTo(INFO);
        assertThat(message(event)).contains("unknown chat").doesNotContain("made-up").doesNotContain(USER);
    }

    @Test
    @DisplayName("A verification for an unknown client URL is logged without the URL and the address")
    void verificationForUnknownClientUrl() {
        logger(ValidationExceptionMapper.class).addAppender(appender);
        newClient().target("http://localhost:" + config.getHttpPort()).path("users/verifications")
            .request().header("Origin", "https://made-up.example").post(json("{\"email\":\"bob@gmail.com\"}")).close();

        LogEvent event = appender.onlyEvent();
        assertThat(event.getLevel()).isEqualTo(INFO);
        assertThat(message(event)).contains("client URL").doesNotContain("made-up").doesNotContain("bob");
    }

    private void postAssertion(String assertion) {
        post("users/federation/sessions", json("{\"assertion\":\"" + assertion + "\"}"));
    }

    @Test
    @DisplayName("Every request has its own id in the log")
    void everyRequestHasItsOwnId() {
        post("users/" + USER + "/devices/made-up-device/challenges", json(""));
        post("users/" + USER + "/devices/made-up-device/challenges", json(""));

        assertThat(appender.events).hasSize(2);
        assertThat(appender.events).extracting(RequestLoggingTest::requestId)
            .allSatisfy(id -> assertThat(id).matches("[0-9a-f]{8}"))
            .doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("The request id is set before the other servlet filters run")
    void requestIdIsSetBeforeOtherFilters() {
        try (Response response = newClient()
            .target("http://localhost:" + config.getHttpPort())
            .path("registrations/invalid-token")
            .request()
            .get()) {
            assertThat(appender.events).isNotEmpty();
        }

        assertThat(appender.events).extracting(RequestLoggingTest::requestId)
            .allSatisfy(id -> assertThat(id).matches("[0-9a-f]{8}"));
    }

    private void post(String path, Entity<?> body) {
        newClient()
            .target("http://localhost:" + config.getHttpPort())
            .path(path)
            .request()
            .header("Origin", "https://secure-doc.store")
            .post(body)
            .close();
    }

    private File userData() {
        return new File(new File("./" + rootPath), USER);
    }

    private static Logger logger(Class<?> type) {
        return (Logger) LogManager.getLogger(type);
    }

    private static String message(LogEvent event) {
        return event.getMessage().getFormattedMessage();
    }

    private static String requestId(LogEvent event) {
        return event.getContextData().getValue(RequestIdFilter.REQUEST_ID);
    }

    private static final class RecordingAppender extends AbstractAppender {

        private final List<LogEvent> events = new CopyOnWriteArrayList<>();

        private RecordingAppender() {
            super("recording", null, null, true, Property.EMPTY_ARRAY);
        }

        @Override
        public void append(LogEvent event) {
            events.add(event.toImmutable());
        }

        private LogEvent onlyEvent() {
            assertThat(events).hasSize(1);
            return events.get(0);
        }
    }
}
