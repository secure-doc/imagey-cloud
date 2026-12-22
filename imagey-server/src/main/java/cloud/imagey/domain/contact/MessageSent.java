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
package cloud.imagey.domain.contact;

import cloud.imagey.domain.document.DocumentId;
import cloud.imagey.domain.user.User;

/**
 * A message was stored in {@code owner}'s chat {@code chatId}. Only both together name a chat: the ids are
 * chosen by the clients, so somebody else can have a document with the same id in their own tree.
 */
public record MessageSent(User owner, DocumentId chatId) {
}
