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
package cloud.imagey.domain.document;

import java.util.Map;

import cloud.imagey.domain.encryption.EncryptedContent;
import cloud.imagey.domain.encryption.EncryptedSharedKey;

/**
 * A document attached to the caller's own tree without a folder (F10a): reachable only through its
 * key entry, e.g. {@code {issuer: groupOwner, kid: groupId}}.
 */
public record DocumentAttachment(
    DocumentId documentId,
    EncryptedContent documentContent,
    EncryptedSharedKey sharedKey,
    Map<FileName, EncryptedContent> files) {

    /** The size of the document and its files in bytes, as stored. */
    public long size() {
        return documentContent.content().length
            + files.values().stream().mapToLong(content -> content.content().length).sum();
    }
}
