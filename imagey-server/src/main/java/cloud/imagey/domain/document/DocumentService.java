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

import java.util.Optional;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.validation.ValidationException;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import cloud.imagey.domain.contact.ContactRepository;
import cloud.imagey.domain.document.AccessPath.Hop;
import cloud.imagey.domain.encryption.EncryptedContent;
import cloud.imagey.domain.encryption.EncryptedSharedKey;
import cloud.imagey.domain.federation.FederationSettings;
import cloud.imagey.domain.user.AccountService;
import cloud.imagey.domain.user.AccountState;
import cloud.imagey.domain.user.User;
import cloud.imagey.infrastructure.PayloadTooLargeException;
import cloud.imagey.infrastructure.PreconditionFailedException;
import cloud.imagey.infrastructure.ResourceConflictException;
import cloud.imagey.infrastructure.ResourceForbiddenException;
import cloud.imagey.infrastructure.ResourceNotFoundException;
import cloud.imagey.infrastructure.common.ETags;

@ApplicationScoped
public class DocumentService {

    private static final Logger LOG = LogManager.getLogger(DocumentService.class);

    @Inject
    private DocumentRepository documentRepository;

    @Inject
    private FederationSettings federationSettings;
    @Inject
    private AccountService accountService;
    @Inject
    private ContactRepository contactRepository;

    /**
     * Takes over a chat or a group from a contact whose account is scheduled for deletion (ADR 0024):
     * the server moves the ciphertext into {@code caller}'s tree, nothing is re-encrypted.
     *
     * @throws DocumentMovedException     if somebody adopted the document already
     * @throws ResourceForbiddenException unless {@code from} is leaving, a contact of {@code caller}, and
     *                                    {@code caller} reaches the document
     * @throws ResourceNotFoundException  if {@code from} has no such document
     * @throws ResourceConflictException  if {@code caller} has a document with this id already
     */
    public void adopt(User caller, DocumentId documentId, User from, AccessPath accessPath) {
        Optional<User> movedTo = documentRepository.findMovedTo(from, documentId);
        if (movedTo.isPresent()) {
            throw new DocumentMovedException(movedTo.get());
        }
        if (accountService.state(from) != AccountState.DELETION_SCHEDULED
            || !contactRepository.findCounterparts(caller).contains(from)
            || !documentRepository.verifyAccess(from, documentId, caller, accessPath)) {
            throw new ResourceForbiddenException("Cannot adopt " + documentId.id());
        }
        if (!documentRepository.documentExists(from, documentId)) {
            throw new ResourceNotFoundException(documentId.id());
        }
        if (documentRepository.documentExists(caller, documentId)) {
            throw new ResourceConflictException("The document exists already");
        }
        documentRepository.move(from, documentId, caller);
    }

    /**
     * Replaces the metadata of a document, or creates it if {@code current} is empty. A document is not
     * distinguished from a folder (a folder's content is its metadata), so writing unconditionally would
     * lose the changes of others (ADR 0011).
     *
     * @param current the metadata as read when the precondition of the request was checked, so that check
     *                and write agree on one snapshot
     * @return the ETag of the written metadata. It is computed instead of read again: a read could already
     *         return the version of somebody else, which the client would overwrite with its next change
     * @throws PreconditionFailedException if the document was changed or created since it was read
     */
    public String updateDocument(
        User owner, DocumentId documentId, EncryptedContent metadata, Optional<EncryptedMetadata> current) {

        requireContent(metadata);
        boolean written = current
            .map(existing -> documentRepository.persistIfCurrent(owner, documentId, metadata, existing.version()))
            .orElseGet(() -> documentRepository.persistIfAbsent(owner, documentId, metadata));
        if (!written) {
            throw new PreconditionFailedException("Document " + documentId.id() + " was modified in the meantime");
        }
        LOG.debug("Stored metadata of document {}", documentId.id());
        return documentRepository.etagOf(metadata);
    }

    /** Stores a file of an existing document. */
    public void storeFile(User owner, DocumentId documentId, FileName fileName, EncryptedContent content) {
        requireExisting(owner, documentId);
        documentRepository.persist(owner, documentId, fileName, content);
        LOG.debug("Stored a file of document {}", documentId.id());
    }

    /**
     * Files a key of an existing document, which is how the owner shares it. A missing document has to be a
     * 404: clients take the 409 of a slot that is already taken for success.
     */
    public void storeKey(User owner, DocumentId documentId, EncryptedSharedKey key) {
        requireExisting(owner, documentId);
        documentRepository.create(owner, documentId, key);
        LOG.debug("Stored a key of document {}", documentId.id());
    }

    /**
     * Gives {@code grantee} the right to add documents to a folder. The right belongs to a grant: only
     * somebody the folder was shared with can be given it.
     */
    public void allowContributions(User owner, DocumentId documentId, User grantee) {
        requireExisting(owner, documentId);
        if (!documentRepository.hasDirectGrant(owner, documentId, grantee)) {
            throw new ResourceConflictException("Document " + documentId.id() + " is not shared with the grantee.");
        }
        documentRepository.allowContributions(owner, documentId, grantee);
        LOG.debug("Allowed contributions to document {}", documentId.id());
    }

    public void denyContributions(User owner, DocumentId documentId, User grantee) {
        requireExisting(owner, documentId);
        documentRepository.denyContributions(owner, documentId, grantee);
        LOG.debug("Denied contributions to document {}", documentId.id());
    }

    /**
     * Adds a freshly uploaded document to an existing folder: the new document's metadata, content
     * files and shared key are stored in {@code caller}'s tree, and the folder document's content
     * (now referencing the new document) is replaced in {@code folderOwner}'s tree. Both are the
     * same account when adding to one's own folder.
     *
     * <p>The upload is rejected unless
     * <ul>
     *   <li>the target folder already exists in {@code folderOwner}'s tree,</li>
     *   <li>{@code caller} owns that folder, or the owner gave {@code caller} the right to contribute to the
     *       shared folder the caller's Access-Path ends at,</li>
     *   <li>the shared key is issued by {@code folderOwner} (it wraps the document key under the
     *       folder key), and</li>
     *   <li>the shared key's {@code kid} is the folder id.</li>
     * </ul>
     *
     * <p>The two-tree write is not transactional: if the folder update fails after the document was
     * stored, the caller is left with an unreferenced document they can re-link by retrying.
     *
     * <p>The folder document's content is replaced with an optimistic-locking write, conditioned on
     * the backend version read for this request (ADR 0011) - not a JVM-local lock, so this is safe
     * even across multiple app instances sharing no local state. If the client sent a {@code
     * folderETag}, a mismatch against that same read is rejected up front with 412 and nothing is
     * written. Either way - with or without a client-supplied {@code folderETag} - the final write
     * itself is still conditioned on that read: a folder changed by someone else in between, even
     * one the client never asked to be told about, is rejected with 412 rather than silently
     * clobbered. The client re-reads the folder, re-applies its change and retries.
     *
     * @throws ResourceNotFoundException   if the target folder does not exist
     * @throws ResourceForbiddenException  if {@code caller} is neither the folder owner nor a member
     * @throws ValidationException         if the shared key is not issued by {@code folderOwner} for this folder
     * @throws PreconditionFailedException if the folder changed since it was read for this request
     * @param accessPath the client-asserted chain proving {@code caller} reaches {@code folderId}
     *                   through a shared folder (ADR 0009); {@code null} for an own-tree or
     *                   direct-grant upload
     * @return the folder document's new ETag, so the caller can set the upload response header (and
     *         chain another change onto it) without re-reading {@code metadata.enc} a third time
     */
    public String uploadDocument(User caller, DocumentUpload upload, AccessPath accessPath) {
        User folderOwner = upload.folderOwner();
        DocumentId folderId = upload.folderId();
        DocumentId documentId = upload.documentId();
        EncryptedSharedKey sharedKey = upload.sharedKey();
        EncryptedMetadata folder = validate(caller, upload, accessPath);

        persistNew(caller, documentId, upload.documentContent());
        documentRepository.create(caller, documentId, sharedKey);
        upload.files().forEach((name, content) -> documentRepository.persist(caller, documentId, name, content));
        boolean written = documentRepository.persistIfCurrent(
            folderOwner, folderId, upload.folderContent(), folder.version());
        if (!written) {
            throw new PreconditionFailedException(
                "Folder " + folderId.id() + " was modified since the client last read it.");
        }

        // Without the users and the folder, which would reveal who shares what (ADR 0009)
        LOG.debug("Stored document {} in a folder", documentId.id());
        return documentRepository.etagOf(upload.folderContent());
    }

    /**
     * Attaches a document to {@code caller}'s own tree without adding it to a folder (F10a): the
     * document, its files and its key entry {@code {issuer, kid}} are stored in {@code caller}'s
     * tree and nothing is written to any other tree. This is the one upload a guest of another
     * server may do (ADR 0013 A14).
     *
     * <p>The key entry names the document the new one belongs to (a group). It is accepted only if
     * {@code caller} belongs to that document: {@code caller} owns it, or holds a direct grant on it
     * (a member). The target's settings document never counts for anyone but its owner, as its key
     * slot is the one its owner can plant a grant in for anyone. A guest is held to the limits of
     * {@link FederationSettings}.
     *
     * @throws ResourceForbiddenException if {@code caller} does not belong to the target; the answer
     *         is the same whether or not the target exists
     * @throws ResourceNotFoundException  if {@code caller} owns a target that does not exist
     * @throws ResourceConflictException  if {@code caller} has a document with this id already, or a
     *                                    guest has reached the limit of documents
     * @throws PayloadTooLargeException   if a guest's upload is larger than the limit
     */
    public void attachDocument(User caller, DocumentAttachment attachment, boolean guest) {
        if (attachment.documentId() == null || attachment.sharedKey() == null) {
            throw new ValidationException("documentId, key and document are required.");
        }
        requireContent(attachment.documentContent());
        EncryptedSharedKey sharedKey = attachment.sharedKey();
        User targetOwner = sharedKey.issuer();
        DocumentId target = new DocumentId(sharedKey.kid().id());
        requireBelongsTo(caller, targetOwner, target);
        if (guest) {
            requireWithinGuestLimits(caller, attachment);
        }
        DocumentId documentId = attachment.documentId();
        if (documentRepository.documentExists(caller, documentId)) {
            throw new ResourceConflictException("Document " + documentId.id() + " already exists.");
        }

        persistNew(caller, documentId, attachment.documentContent());
        attachment.files().forEach((name, content) -> documentRepository.persist(caller, documentId, name, content));
        documentRepository.create(caller, documentId, sharedKey);
        LOG.debug("Attached document {}", documentId.id());
    }

    private void requireBelongsTo(User caller, User targetOwner, DocumentId target) {
        if (caller.equals(targetOwner)) {
            if (!documentRepository.documentExists(caller, target)) {
                throw new ResourceNotFoundException("Attaching refused: the target does not exist");
            }
            return;
        }
        boolean isSettingsDocument = target.id().equals(targetOwner.id().id());
        if (isSettingsDocument || !documentRepository.hasDirectGrant(targetOwner, target, caller)) {
            throw new ResourceForbiddenException("Attaching refused: the caller does not belong to the target");
        }
    }

    private void requireWithinGuestLimits(User caller, DocumentAttachment attachment) {
        if (attachment.size() > federationSettings.guestMaxUploadBytes()) {
            throw new PayloadTooLargeException("A guest upload of " + attachment.size() + " bytes is too large.");
        }
        if (documentRepository.countDocuments(caller) >= federationSettings.guestMaxDocuments()) {
            throw new ResourceConflictException("Attaching refused: the guest has reached the limit of documents");
        }
    }

    /** @return the folder's metadata as read for this request - its {@code version} feeds the CAS write above */
    private EncryptedMetadata validate(User caller, DocumentUpload upload, AccessPath accessPath) {
        requireComplete(upload);
        requireContent(upload.folderContent());
        requireContent(upload.documentContent());
        User folderOwner = upload.folderOwner();
        DocumentId folderId = upload.folderId();
        EncryptedSharedKey sharedKey = upload.sharedKey();
        // Checked before the folder is loaded: a stranger must not learn whether a document exists.
        requireFolderAccess(folderOwner, caller, folderId, accessPath);
        EncryptedMetadata folder = documentRepository.loadEncryptedMetadataWithETag(folderOwner, folderId)
            .orElseThrow(() -> new ResourceNotFoundException("Upload refused: the folder does not exist"));
        if (documentRepository.documentExists(caller, upload.documentId())) {
            // This endpoint adds a *new* document. A documentId that already names one of the
            // caller's own documents (documentList, chatList, a folder, ...) would otherwise have
            // its metadata silently overwritten before create() 409s on the write-once key file.
            throw new ResourceConflictException("Document " + upload.documentId().id() + " already exists.");
        }
        if (!folderOwner.equals(sharedKey.issuer())) {
            throw new ValidationException("The shared key issuer must be the folder owner.");
        }
        if (!folderId.id().equals(sharedKey.kid().id())) {
            throw new ValidationException("The shared key kid must be the folder id.");
        }
        if (upload.folderETag() != null && !ETags.matches(upload.folderETag(), folder.etag())) {
            throw new PreconditionFailedException(
                "Folder " + folderId.id() + " was modified since the client last read it.");
        }
        return folder;
    }

    private static void requireComplete(DocumentUpload upload) {
        // folderContent / documentContent come from required multipart parts - a missing part is
        // already a 400 from the multipart provider before this method runs, so they are never null here.
        if (upload.folderOwner() == null || upload.folderId() == null
            || upload.documentId() == null || upload.sharedKey() == null) {
            throw new ValidationException("folderOwner, folderId, documentId, key, folder and document are all required.");
        }
    }

    private void requireFolderAccess(User folderOwner, User caller, DocumentId folderId, AccessPath accessPath) {
        if (caller.equals(folderOwner)) {
            return;
        }
        // ADR 0004 amendment: membership grants reading, not writing. Writing needs the owner's
        // explicit right for this very caller on a shared folder the caller's Access-Path passes -
        // any of them, so a read-only share deeper down does not hide a right further up - and so
        // covers everything below it. A folder of the caller's own tree on the path needs none: it
        // is his. The caller's settings document is no such folder: its slot is the one a direct
        // grant is filed under, which its owner can plant for anyone. The answer is the same for
        // "not a member", "no right" and "does not exist".
        boolean allowed = documentRepository.findTermini(folderOwner, folderId, caller, accessPath).stream()
            .filter(terminus -> !terminus.isSettingsDocument())
            .anyMatch(terminus -> mayContribute(terminus, caller));
        if (!allowed) {
            throw new ResourceForbiddenException("Upload refused: the caller may not add to the folder");
        }
    }

    private boolean mayContribute(Hop terminus, User caller) {
        return terminus.owner().equals(caller)
            || documentRepository.allowsContributions(terminus.owner(), terminus.doc(), caller);
    }

    // Again, although existence was checked before: another request may have created it in the meantime.
    private void persistNew(User owner, DocumentId documentId, EncryptedContent metadata) {
        if (!documentRepository.persistIfAbsent(owner, documentId, metadata)) {
            throw new ResourceConflictException("Document " + documentId.id() + " already exists.");
        }
    }

    // Encrypted content is never empty, but an empty one would make the document unreadable.
    private static void requireContent(EncryptedContent content) {
        if (content == null || content.content().length == 0) {
            throw new ValidationException("The encrypted content must not be empty.");
        }
    }

    private void requireExisting(User owner, DocumentId documentId) {
        if (!documentRepository.documentExists(owner, documentId)) {
            throw new ResourceNotFoundException("Write refused: the document does not exist");
        }
    }
}
