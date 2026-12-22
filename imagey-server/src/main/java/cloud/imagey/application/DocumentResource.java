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
import static jakarta.ws.rs.core.Response.Status.CONFLICT;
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
import jakarta.json.Json;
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

import cloud.imagey.application.authentication.SessionGuest;
import cloud.imagey.domain.document.AccessPath;
import cloud.imagey.domain.document.DocumentAttachment;
import cloud.imagey.domain.document.DocumentId;
import cloud.imagey.domain.document.DocumentMovedException;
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
import cloud.imagey.domain.user.UserId;
import cloud.imagey.infrastructure.ResourceForbiddenException;

/**
 * Stores and delivers <em>Documents</em> (see {@code CONTEXT.md}): their metadata, files and keys. All of it
 * is encrypted by the clients, so the server cannot tell a folder from an image. It only knows who may
 * access what, and even that just as hashes: a member proves with an {@link AccessPath} that they reach a
 * document (ADR 0009).
 *
 * <p>The <em>owner</em> of a tree may write to it, a <em>member</em> may only read. The one exception is the
 * upload: it stores the new document in the tree of the caller and adds it to a folder that may belong to
 * somebody else, if they gave the caller the <em>Contribution Right</em> (ADR 0004). {@link DocumentService}
 * checks that.
 *
 * <p>Several clients may change a folder at the same time. Clients therefore send the {@code ETag} they have
 * read, and get a 412 if the document has changed since (ADR 0011).
 */
@ApplicationScoped
@Path("{userId}/documents")
public class DocumentResource {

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

    /** Takes over a chat or group of a contact who is deleting the account (ADR 0024). */
    @POST
    @RolesAllowed("owner")
    @Path("{documentId}/adoption")
    @Consumes(APPLICATION_JSON)
    @Produces(APPLICATION_JSON)
    public Response adopt(
        @PathParam("userId") User caller,
        @PathParam("documentId") DocumentId documentId,
        AdoptionRequest request) {

        AccessPath accessPath = (AccessPath) httpRequest.getAttribute(AccessPath.class.getName());
        try {
            documentService.adopt(caller, documentId, new User(new UserId(request.from())), accessPath);
            return ok().build();
        } catch (DocumentMovedException e) {
            return Response.status(CONFLICT)
                .entity(Json.createObjectBuilder().add("owner", e.owner().id().id()).build().toString())
                .build();
        }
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
        // Without a tag for a missing document: it fails an If-Match then. Not with Optional.map, because
        // the result is null if the precondition is met.
        ResponseBuilder preconditionFailure = current.isPresent()
            ? request.evaluatePreconditions(new EntityTag(current.get().etag()))
            : request.evaluatePreconditions();
        if (preconditionFailure != null) {
            return preconditionFailure.build();
        }
        // Hand back the new ETag so the client can chain another save without a re-read - the PUT
        // response is otherwise the only place it can learn the post-write tag (a 204 with no tag
        // leaves the client on a stale ETag and its next save 412s).
        String etag = documentService.updateDocument(user, documentId, metadata, current);
        return noContent().tag(new EntityTag(etag)).build();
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

        documentService.storeFile(user, documentId, new FileName(contentId.id()), content);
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

        documentService.storeKey(user, documentId, key);
        return ok().build();
    }

    @PUT
    @RolesAllowed("owner")
    @Path("{documentId}/contributions/{grantee}")
    public Response allowContributions(
        @PathParam("userId") User user,
        @PathParam("documentId") DocumentId documentId,
        @PathParam("grantee") User grantee) {

        documentService.allowContributions(user, documentId, grantee);
        return noContent().build();
    }

    @DELETE
    @RolesAllowed("owner")
    @Path("{documentId}/contributions/{grantee}")
    public Response denyContributions(
        @PathParam("userId") User user,
        @PathParam("documentId") DocumentId documentId,
        @PathParam("grantee") User grantee) {

        documentService.denyContributions(user, documentId, grantee);
        return noContent().build();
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

    /** The contact whose chat or group is taken over. */
    public record AdoptionRequest(String from) {
    }
}
