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

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import org.eclipse.microprofile.config.inject.ConfigProperty;

import cloud.imagey.domain.mail.Email;
import cloud.imagey.infrastructure.TooManyRequestsException;
import cloud.imagey.infrastructure.federation.RateLimiter;

/**
 * How often somebody can ask for a login or registration mail. Anybody can do that for any address, so without
 * these limits they could flood a mailbox or try out which addresses have an account.
 *
 * <p>Whoever uses up the limit of an address does not lock out its owner: the links of the mails that
 * were sent are valid for a day.
 */
@ApplicationScoped
public class VerificationLimits {

    private static final int MAX_KEYS = 10_000;
    private static final Duration LIMIT_WINDOW = Duration.ofHours(1);

    // The defaults live here, not in the main microprofile-config.properties, because a value there
    // would compete with the one of the test configuration.
    @Inject
    @ConfigProperty(name = "verifications.per-hour-and-address", defaultValue = "5")
    private int requestsPerAddress;
    @Inject
    @ConfigProperty(name = "verifications.per-hour-and-client", defaultValue = "20")
    private int requestsPerClient;
    @Inject
    private Clock clock;

    // Per instance: this server runs as one instance.
    private final RateLimiter addresses = new RateLimiter(MAX_KEYS);
    private final RateLimiter clients = new RateLimiter(MAX_KEYS);

    /**
     * Counts a request, whether or not it leads to a mail: otherwise the limit would reveal who has an account.
     *
     * @param client the network address of the client
     */
    public void require(Email email, String client) {
        // The client first, so that its refused requests do not use up the limit of the address
        require(clients, client, requestsPerClient, "Verification refused: too many requests of this client");
        require(addresses, email.address(), requestsPerAddress, "Verification refused: too many requests for this address");
    }

    private void require(RateLimiter limiter, String key, int limit, String reason) {
        limiter.tryAcquire(key, limit, LIMIT_WINDOW, clock.instant()).ifPresent(wait -> {
            throw new TooManyRequestsException(reason, wait);
        });
    }
}
