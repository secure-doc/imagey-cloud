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

import java.util.Locale;

/** Who may create an account on this server, see {@link RegistrationSettings}. */
public enum RegistrationMode {
    /** Self-registration and invitations create accounts. */
    OPEN,
    /** Only invitations create accounts. */
    INVITE,
    /** Nobody creates an account; existing users keep signing in. */
    CLOSED;

    /** @throws IllegalStateException for a value that is none of the modes */
    public static RegistrationMode parse(String value) {
        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(
                "registration.mode must be one of open, invite, closed but is '" + value + "'", e);
        }
    }

    public boolean allowsSelfRegistration() {
        return this == OPEN;
    }

    public boolean allowsInvitations() {
        return this != CLOSED;
    }
}
