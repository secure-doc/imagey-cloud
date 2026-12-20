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

import static jakarta.servlet.http.HttpServletResponse.SC_LENGTH_REQUIRED;
import static jakarta.servlet.http.HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE;

import java.io.IOException;
import java.util.Locale;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.annotation.WebFilter;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import cloud.imagey.application.infrastructure.CorsFilter;
import cloud.imagey.domain.federation.FederationSettings;

/**
 * Caps the body of a guest request (F10) before CXF reads it: CXF parses a multipart body before any
 * JAX-RS filter runs and has no size limit of its own, so the limit has to be enforced here, on the
 * declared {@code Content-Length}. A multipart body without one (chunked) is refused, as it could
 * not be capped. A guest is recognised by its bearer header (ADR 0013 A4); whether the token is
 * valid does not matter, a forged one is capped as well.
 */
@ApplicationScoped
@WebFilter(urlPatterns = "/users/*", asyncSupported = true)
public class GuestBodyLimitFilter extends HttpFilter {

    // Room for the multipart framing and the metadata part on top of the payload limit.
    private static final long OVERHEAD = 1024 * 1024;

    @Inject
    private FederationSettings federationSettings;

    @Override
    protected void doFilter(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        boolean guest = GuestPolicy.usesBearer(federationSettings.enabled(), request.getHeader("Authorization"));
        if (guest) {
            long length = request.getContentLengthLong();
            String contentType = request.getContentType();
            boolean multipart = contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("multipart/");
            if (length > federationSettings.guestMaxUploadBytes() + OVERHEAD) {
                refuse(response, SC_REQUEST_ENTITY_TOO_LARGE);
                return;
            }
            if (multipart && length < 0) {
                refuse(response, SC_LENGTH_REQUIRED);
                return;
            }
        }
        chain.doFilter(request, response);
    }

    // Answered before JAX-RS, so CorsFilter never sees it: a guest is always cross-origin, and
    // without these headers its browser would report a network error instead of the status.
    private void refuse(HttpServletResponse response, int status) {
        response.setStatus(status);
        response.setHeader("Connection", "close");
        CorsFilter.GUEST_HEADERS.forEach(response::setHeader);
    }
}
