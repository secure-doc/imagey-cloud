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
package cloud.imagey.application.authentication;

import static jakarta.servlet.http.HttpServletResponse.SC_NOT_FOUND;
import static jakarta.servlet.http.HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE;

import java.io.IOException;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.annotation.WebFilter;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import cloud.imagey.application.infrastructure.BufferedRequest;
import cloud.imagey.domain.federation.FederationSettings;

/**
 * Caps the body of the public federation calls before it is read. Nobody is authenticated there, and the
 * limit of requests per client is only checked after the whole body was parsed. A body without a
 * {@code Content-Length} is fine, as a proxy may forward it that way: never more than the limit is read.
 */
@ApplicationScoped
@WebFilter(urlPatterns = "/users/federation/*", asyncSupported = true)
public class FederationBodyLimitFilter extends HttpFilter {

    // An assertion and an invitation token have at most 4096 characters each
    private static final int MAX_BODY = 16 * 1024;

    @Inject
    private FederationSettings settings;

    @Override
    protected void doFilter(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (!settings.enabled()) {
            // As the resource answers, but without reading a body and without the CORS headers of refuse
            response.setStatus(SC_NOT_FOUND);
            return;
        }
        byte[] body = request.getInputStream().readNBytes(MAX_BODY + 1);
        if (body.length > MAX_BODY) {
            GuestBodyLimitFilter.refuse(response, SC_REQUEST_ENTITY_TOO_LARGE);
            return;
        }
        chain.doFilter(new BufferedRequest(request, body), response);
    }
}
