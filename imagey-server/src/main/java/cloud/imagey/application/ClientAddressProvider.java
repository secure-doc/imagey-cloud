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

import java.util.Collections;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;

import cloud.imagey.domain.federation.FederationSettings;
import cloud.imagey.infrastructure.federation.ClientAddress;

/** The network address of the client, by which the requests of callers without a session are limited. */
@ApplicationScoped
public class ClientAddressProvider {

    @Inject
    private FederationSettings settings;

    // All lines of the header: a proxy may add its own line after one that the client has sent
    public String clientOf(HttpServletRequest request) {
        String forwardedFor = String.join(",", Collections.list(request.getHeaders("X-Forwarded-For")));
        return ClientAddress.of(request.getRemoteAddr(), forwardedFor, settings.trustedProxies());
    }
}
