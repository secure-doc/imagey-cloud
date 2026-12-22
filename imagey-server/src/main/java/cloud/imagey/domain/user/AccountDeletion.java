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

import static java.util.Objects.requireNonNull;

import java.time.Instant;

/**
 * The scheduled deletion of an account (ADR 0024), stored in {@code account.json}.
 *
 * @param requestedAt   when the owner asked for it
 * @param deleteAfter   from when on the sweep may purge the account
 * @param emailIndexKey the key of the e-mail index entry ({@code index/email-hash/<hmac>}) that
 *                      points to the account: the server cannot derive it from anything else
 * @param purging       set by the sweep before it removes anything; a lease, and the sign that a
 *                      cancel is too late
 */
public record AccountDeletion(Instant requestedAt, Instant deleteAfter, String emailIndexKey, boolean purging) {

    public AccountDeletion {
        requireNonNull(requestedAt, "requestedAt");
        requireNonNull(deleteAfter, "deleteAfter");
        requireNonNull(emailIndexKey, "emailIndexKey");
    }

    public AccountDeletion asPurging() {
        return new AccountDeletion(requestedAt, deleteAfter, emailIndexKey, true);
    }
}
