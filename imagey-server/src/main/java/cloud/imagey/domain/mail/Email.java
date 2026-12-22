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
package cloud.imagey.domain.mail;

import java.util.regex.Pattern;

public record Email(String address) {

    private static final int MAX_LENGTH = 254;
    // No characters that make a list, a name or a comment of it (RFC 5322): the server mails to one address only.
    private static final String PART = "[^@\\s\\p{Cntrl},;:<>()\\[\\]\"\\\\]+";
    private static final Pattern MAILBOX = Pattern.compile(PART + "@" + PART + "\\." + PART);

    public Email {
        address = address.toLowerCase();
    }

    /** Whether this is a single plain address, i.e. whether a mail may be sent to it. Says nothing about its existence. */
    public boolean isMailbox() {
        return address.length() <= MAX_LENGTH && MAILBOX.matcher(address).matches();
    }
}
