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

import static jakarta.ws.rs.core.MediaType.APPLICATION_JSON;
import static jakarta.ws.rs.core.MediaType.APPLICATION_OCTET_STREAM;
import static jakarta.ws.rs.core.MediaType.MULTIPART_FORM_DATA;
import static jakarta.ws.rs.core.Response.created;
import static jakarta.ws.rs.core.Response.noContent;
import static jakarta.ws.rs.core.Response.ok;
import static java.util.Optional.ofNullable;

import java.io.IOException;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import jakarta.annotation.security.RolesAllowed;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.Request;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.Response.ResponseBuilder;
import jakarta.ws.rs.core.UriInfo;

import org.apache.cxf.jaxrs.ext.multipart.Attachment;
import org.apache.cxf.jaxrs.ext.multipart.Multipart;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import cloud.imagey.application.authentication.SessionGuest;
import cloud.imagey.domain.document.AccessPath;
import cloud.imagey.domain.document.DocumentAttachment;
import cloud.imagey.domain.document.DocumentId;
import cloud.imagey.domain.document.DocumentRepository;
import cloud.imagey.domain.document.DocumentService;
import cloud.imagey.domain.document.DocumentUpload;
import cloud.imagey.domain.document.EncryptedMetadata;
import cloud.imagey.domain.document.FileName;
import cloud.imagey.domain.document.UploadMetadata;
import cloud.imagey.domain.document.WrappedKey;
import cloud.imagey.domain.encryption.EncryptedContent;
import cloud.imagey.domain.encryption.EncryptedSharedKey;
import cloud.imagey.domain.token.Kid;
import cloud.imagey.domain.user.User;
import cloud.imagey.infrastructure.ResourceConflictException;
import cloud.imagey.infrastructure.ResourceForbiddenException;

@ApplicationScoped
@Path("{userId}/documents")
public class DocumentResource {

    private static final Logger LOG = LogManager.getLogger(DocumentResource.class);

    @Inject
    private DocumentRepository documentRepository;

    @Inject
    private DocumentService documentService;

    @Context
    private HttpServletRequest httpRequest;

    @GET
    @RolesAllowed({"owner", "member"})
    @Path("{documentId}")
    @Produces(APPLICATION_OCTET_STREAM)
    public Response getDocument(
        @PathParam("userId") User user,
        @PathParam("documentId") DocumentId documentId) throws IOException {

        EncryptedMetadata metadata = documentRepository.loadEncryptedMetadataWithETag(user, documentId)
            .orElseThrow(NotFoundException::new);
        return ok(metadata.content()).tag(new EntityTag(metadata.etag())).build();
    }

    @PUT
    @RolesAllowed("owner")
    @Path("{documentId}")
    @Consumes(APPLICATION_OCTET_STREAM)
    public Response updateDocument(
        @PathParam("userId") User user,
        @PathParam("documentId") DocumentId documentId,
        EncryptedContent metadata,
        @Context Request request) throws IOException {

        Optional<EncryptedMetadata> current = documentRepository.loadEncryptedMetadataWithETag(user, documentId);
        Optional<Response> preconditionFailure = current.flatMap(existing ->
            ofNullable(request.evaluatePreconditions(new EntityTag(existing.etag()))).map(ResponseBuilder::build));
        if (preconditionFailure.isPresent()) {
            return preconditionFailure.get();
        }

        // A document is not distinguished from a folder (a folder's content IS its metadata.enc, see
        // DocumentService#uploadDocument) - writing here unconditionally once evaluatePreconditions()
        // above passed would leave the exact "document vanishes" race ADR 0011 closed for uploads
        // open on this endpoint. Guard with the same version read above instead of a fresh one, so
        // the precondition check and the write agree on one snapshot.
        boolean written = current
            .map(existing -> documentRepository.persistIfCurrent(user, documentId, metadata, existing.version()))
            .orElseGet(() -> {
                documentRepository.persist(user, documentId, metadata);
                return true;
            });
        if (!written) {
            return Response.status(Response.Status.PRECONDITION_FAILED).build();
        }

        // Hand back the new ETag so the client can chain another save without a re-read - the PUT
        // response is otherwise the only place it can learn the post-write tag (a 204 with no tag
        // leaves the client on a stale ETag and its next save 412s).
        ResponseBuilder response = noContent();
        documentRepository.getETag(user, documentId).ifPresent(etag -> response.tag(new EntityTag(etag)));
        return response.build();
    }

    @GET
    @RolesAllowed({"owner", "member"})
    @Path("{documentId}/files/{contentId}")
    @Produces(APPLICATION_OCTET_STREAM)
    public EncryptedContent getDocumentContent(
        @PathParam("userId") User user,
        @PathParam("documentId") DocumentId documentId,
        @PathParam("contentId") DocumentId contentId) throws IOException {

        return documentRepository.loadContent(user, documentId, contentId).orElseThrow(NotFoundException::new);
    }

    @PUT
    @RolesAllowed("owner")
    @Path("{documentId}/files/{contentId}")
    @Consumes(APPLICATION_OCTET_STREAM)
    public Response storeDocumentContent(
        @PathParam("userId") User user,
        @PathParam("documentId") DocumentId documentId,
        @PathParam("contentId") DocumentId contentId,
        EncryptedContent content) throws IOException {

        documentRepository.persist(user, documentId, new FileName(contentId.id()), content);
        return ok().build();
    }

    @GET
    @RolesAllowed({"owner", "member"})
    @Path("{documentId}/keys/{kid}")
    @Produces(APPLICATION_JSON)
    public Map<String, String> getSharedKey(
        @PathParam("userId") User user,
        @PathParam("documentId") DocumentId documentId,
        @PathParam("kid") Kid kid) throws IOException {

        WrappedKey key = documentRepository.findDocumentKey(user, documentId, kid)
            .orElseThrow(NotFoundException::new);
        // { "sharedKey": "<ciphertext>" } - issuer / kid are no longer disclosed (ADR 0009). A
        // Map rather than the WrappedKey record so the reflective record writer emits an object
        // instead of unwrapping the single component to a bare string.
        return Map.of("sharedKey", key.sharedKey().content());
    }

    @POST
    @RolesAllowed("owner")
    @Path("{documentId}/keys")
    @Consumes(APPLICATION_JSON)
    public Response storeSharedKey(
        @PathParam("userId") User user,
        @PathParam("documentId") DocumentId documentId,
        EncryptedSharedKey key) throws IOException {

        documentRepository.create(user, documentId, key);
        return ok().build();
    }

    @PUT
    @RolesAllowed("owner")
    @Path("{documentId}/contributions/{grantee}")
    public Response allowContributions(
        @PathParam("userId") User user,
        @PathParam("documentId") DocumentId documentId,
        @PathParam("grantee") User grantee) {

        requireExisting(user, documentId);
        // The right belongs to a grant: only somebody the folder was shared with can be given it.
        if (!documentRepository.hasDirectGrant(user, documentId, grantee)) {
            throw new ResourceConflictException("Document " + documentId.id() + " is not shared with the grantee.");
        }
        documentRepository.allowContributions(user, documentId, grantee);
        return noContent().build();
    }

    @DELETE
    @RolesAllowed("owner")
    @Path("{documentId}/contributions/{grantee}")
    public Response denyContributions(
        @PathParam("userId") User user,
        @PathParam("documentId") DocumentId documentId,
        @PathParam("grantee") User grantee) {

        requireExisting(user, documentId);
        documentRepository.denyContributions(user, documentId, grantee);
        return noContent().build();
    }

    private void requireExisting(User user, DocumentId documentId) {
        if (!documentRepository.documentExists(user, documentId)) {
            throw new NotFoundException();
        }
    }

    @POST
    @RolesAllowed("owner")
    @Consumes(MULTIPART_FORM_DATA)
    public Response uploadDocument(
        @Context UriInfo uriInfo,
        @PathParam("userId") User user,
        @Multipart("metadata") UploadMetadata metadata,
        @Multipart(value = "folder", required = false) EncryptedContent folderContent,
        @Multipart("document") EncryptedContent documentContent,
        List<Attachment> files) throws IOException {

        Map<FileName, EncryptedContent> uploadedFiles = uploadedFiles(files);
        boolean guest = SessionGuest.of(httpRequest).isPresent();
        requireFolderPartsTogether(metadata, folderContent != null);
        if (folderContent == null) {
            documentService.attachDocument(
                user, new DocumentAttachment(metadata.documentId(), documentContent, metadata.key(), uploadedFiles), guest);
            return created(uriInfo.getAbsolutePathBuilder().path(metadata.documentId().id()).build()).build();
        }
        if (guest) {
            // A guest has no folders on this server and may not write into anyone's.
            throw new ResourceForbiddenException("A guest may only attach documents.");
        }

        DocumentUpload upload = new DocumentUpload(
            metadata.folderOwner(),
            metadata.folderId(),
            folderContent,
            metadata.folderETag(),
            metadata.documentId(),
            documentContent,
            metadata.key(),
            uploadedFiles);
        AccessPath accessPath = (AccessPath) httpRequest.getAttribute(AccessPath.class.getName());
        String folderETag = documentService.uploadDocument(user, upload, accessPath);

        URI location = uriInfo.getAbsolutePathBuilder().path(metadata.documentId().id()).build();
        // Hand back the folder's new ETag (computed by the service from the bytes it just wrote, so
        // no extra read here) - the client chains another change onto it without a re-read, and a
        // retry after a 412 lands on a known-fresh value.
        return created(location).tag(new EntityTag(folderETag)).build();
    }

    private static Map<FileName, EncryptedContent> uploadedFiles(List<Attachment> files) throws IOException {
        Map<FileName, EncryptedContent> uploadedFiles = new LinkedHashMap<>();
        for (Attachment attachment: ofNullable(files).orElseGet(List::of)) {
            if (attachment.getContentDisposition().getFilename() != null) {
                uploadedFiles.put(
                    new FileName(attachment.getContentDisposition().getFilename()),
                    new EncryptedContent(attachment.getObject(byte[].class)));
            }
        }
        return uploadedFiles;
    }

    // Either a folder upload (folder, folderOwner and folderId) or an attach (none of the three).
    private static void requireFolderPartsTogether(UploadMetadata metadata, boolean hasFolder) {
        boolean hasTarget = metadata.folderOwner() != null && metadata.folderId() != null;
        boolean hasPartOfTarget = metadata.folderOwner() != null || metadata.folderId() != null;
        if (hasFolder ? !hasTarget : hasPartOfTarget) {
            throw new BadRequestException("A folder upload needs folderOwner, folderId and folder together.");
        }
    }
}
