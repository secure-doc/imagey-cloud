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

import java.time.Instant;
import java.util.Optional;

import jakarta.servlet.http.HttpServletRequest;

/**
 * When a device challenge was last answered for the current session (ADR 0024).
 * {@link RolesFilter} decodes the session cookie once and publishes the claim as a request attribute.
 */
public final class SessionAuthTime {

    private static final String ATTRIBUTE = SessionAuthTime.class.getName();

    private SessionAuthTime() {
    }

    static void set(HttpServletRequest request, Optional<Instant> authTime) {
        request.setAttribute(ATTRIBUTE, authTime);
    }

    @SuppressWarnings("unchecked")
    public static Optional<Instant> of(HttpServletRequest request) {
        Object authTime = request.getAttribute(ATTRIBUTE);
        return authTime instanceof Optional<?> optional ? (Optional<Instant>) optional : Optional.empty();
    }
}
