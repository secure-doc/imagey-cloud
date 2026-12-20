import { cryptoService } from "../authentication/CryptoService";
import { UserId } from "../authentication/UserId";
import { Settings } from "../contexts/AuthenticationContext";
import { imageService } from "../image/ImageService";
import Document from "./Document";
import DocumentMetadata, {
  BaseMetadata,
  FolderEntry,
  FolderMetadata,
  NewDocumentMetadata,
} from "./DocumentMetadata";
import {
  DocumentRepository,
  documentRepository,
  HttpError,
  PreconditionFailedError,
} from "./DocumentRepository";

// How often storeDocument re-reads the parent folder and retries after the
// server rejected the upload because the folder changed concurrently.
const MAX_FOLDER_UPDATE_RETRIES = 3;

// Thrown by loadDocument (and anything built on it) when a document could
// not be fetched or decrypted - a network failure, a wrong/missing key, or
// corrupt/unexpected content. Callers that want a document load to be
// non-fatal (e.g. "show initials instead of an avatar") catch this
// explicitly rather than relying on a placeholder sentinel value.
export class DocumentLoadError extends Error {
  constructor(
    public readonly documentId: string,
    public readonly cause?: unknown,
  ) {
    super(`Failed to load document ${documentId}`);
    this.name = "DocumentLoadError";
  }
}

// The result of adding a child (document or sub-folder) to a folder: the new
// child's metadata plus the parent folder's state *after* the write - its full
// document list (which, after a concurrent-change retry, also picks up whatever
// siblings were added meanwhile) and its new revision - so the caller can keep
// its in-memory folder fresh for the next change without a re-fetch.
export interface StoreResult {
  document: NewDocumentMetadata;
  parentFolderDocuments: FolderEntry[];
  parentFolderRevision: string | null;
}

export type DocumentService = ReturnType<typeof createDocumentService>;

// Thrown by attachCopy when the server refuses another document because the guest has used up
// its quota there.
export class GuestQuotaExceeded extends Error {
  constructor() {
    super("Guest quota exceeded");
    this.name = "GuestQuotaExceeded";
  }
}

// The metadata properties that name a file of the document, for the types that may be copied
// into a group on another server. Anything else (a folder lists its children and the contacts
// it is shared with) is not copied: the copy would disclose names and structure.
function copyableFileProperties(source: DocumentMetadata): string[] {
  switch (source.type) {
    case "image":
      return ["contentId", "smallImageId", "mediumImageId"];
    case "file":
      return ["contentId"];
    case "publicProfile":
      return ["avatarId"];
    default:
      throw new Error(`A ${source.type} cannot be copied to another server`);
  }
}

// What attachCopy needs of the service the original lives on (a named type: the service's own
// type would refer to itself).
interface FileReader {
  loadFileContent: (
    owner: string,
    documentId: string,
    fileId: string,
    documentKey: JsonWebKey,
    accessPath?: string,
  ) => Promise<ArrayBuffer>;
}

// One service per server: the services talk to whatever repository they are given
// (own server or, via a guest session, another one - ADR 0013, F8).
export function createDocumentService(
  repository: DocumentRepository,
  // The server the repository talks to (undefined = own server): stamped on every loaded
  // document, so whoever holds it later reaches its content on the right server.
  origin?: string,
) {
  const service = {
    // `wrappingKey` is normally a symmetric parent-document key (a folder,
    // the "chats" document, ...). Pass `privateKey` too when the key entry
    // was instead ECDH-wrapped for a specific recipient (a document or chat
    // shared with someone outside its own folder hierarchy) - in that case
    // `wrappingKey` is the *other* party's public key, not a symmetric key.
    loadKey: async (
      userId: string,
      documentId: string,
      kid: string,
      wrappingKey: JsonWebKey,
      privateKey?: JsonWebKey,
      accessPath?: string,
    ): Promise<JsonWebKey> => {
      const key = await repository.loadKey(userId, documentId, kid, accessPath);
      return cryptoService.decryptKey(key.sharedKey, wrappingKey, privateKey);
    },
    storeFolder: async (
      userId: string,
      name: string,
      parentFolder: Document<FolderMetadata>,
      parentFolderKey: JsonWebKey,
      // Access-Path chain for contributing into a contact's shared folder reached
      // transitively (ADR 0009); omit when the folder is your own or shared with
      // you directly.
      accessPath?: string,
    ): Promise<StoreResult> => {
      const file = new File([], name, { type: "Folder" });
      return service.storeDocument(
        userId,
        file,
        parentFolder,
        parentFolderKey,
        accessPath,
      );
    },

    storeDocument: async (
      userId: string,
      file: File,
      parentFolder: Document<FolderMetadata>,
      parentFolderKey: JsonWebKey,
      // Access-Path chain for contributing into a contact's shared folder reached
      // transitively (ADR 0009); omit when the folder is your own or shared with
      // you directly.
      accessPath?: string,
    ): Promise<StoreResult> => {
      // The File/Blob spec ASCII-lowercases `type`, so storeFolder's
      // `new File([], name, { type: "Folder" })` arrives here as "folder"
      // regardless of how it was spelled at the call site.
      const isFolder = file.type.toLowerCase() === "folder";
      const buffers: ArrayBuffer[] = isFolder ? [] : [await file.arrayBuffer()];
      const documentKey = await cryptoService.generateSymmetricKey();
      const documentId = cryptoService.generateUuid();
      const contentId = isFolder ? undefined : cryptoService.generateUuid();
      // The parent folder may belong to someone who shared it with us; its key is theirs, so the new
      // document's key entry is issued by them, and its content update goes to their tree.
      const folderOwner = parentFolder.owner ?? userId;

      let documentMetadata: NewDocumentMetadata;
      let folderEntryBase: Omit<FolderEntry, "sharedKey">;
      if (isFolder) {
        documentMetadata = {
          documentId,
          name: file.name,
          owner: folderOwner,
          key: documentKey,
          type: "folder",
          documents: [],
        };
        folderEntryBase = { documentId, name: file.name, type: "folder" };
      } else if (imageService.isImage(file.type)) {
        const scaledImages = await imageService.scale(file);
        buffers.push(scaledImages.smallImage);
        buffers.push(scaledImages.normalImage);
        const smallImageId = cryptoService.generateUuid();
        const mediumImageId = cryptoService.generateUuid();
        documentMetadata = {
          documentId,
          name: file.name,
          owner: folderOwner,
          key: documentKey,
          type: "image",
          mimeType: file.type,
          size: file.size,
          contentId: contentId as string,
          smallImageId,
          mediumImageId,
        };
        folderEntryBase = {
          documentId,
          name: file.name,
          type: "image",
          mimeType: file.type,
          mediumImageId,
        };
      } else {
        documentMetadata = {
          documentId,
          name: file.name,
          owner: folderOwner,
          key: documentKey,
          type: "file",
          mimeType: file.type,
          size: file.size,
          contentId: contentId as string,
        };
        folderEntryBase = {
          documentId,
          name: file.name,
          type: "file",
          mimeType: file.type,
        };
      }

      const encryptedContent = await cryptoService.encryptDocument(
        documentKey,
        [
          new TextEncoder().encode(JSON.stringify(documentMetadata)).buffer,
          ...buffers,
        ],
      );
      const files: { filename: string; buffer: ArrayBuffer }[] = [];
      if (contentId) {
        files.push({ filename: contentId, buffer: encryptedContent[1] });
      }
      if (documentMetadata.type === "image") {
        files.push({
          filename: documentMetadata.smallImageId,
          buffer: encryptedContent[2],
        });
        files.push({
          filename: documentMetadata.mediumImageId,
          buffer: encryptedContent[3],
        });
      }

      // Adding the document to the folder is a read-modify-write of the folder's
      // (encrypted, so un-mergeable server-side) document list. If the folder
      // changed since we loaded it - e.g. a sibling upload, or another device -
      // the server rejects the upload with 412; we then re-read the folder,
      // re-apply our addition and retry so the concurrent change is not lost.
      let currentDocuments = parentFolder.documents;
      let currentRevision: string | null = parentFolder.revision;
      // Carried along unchanged, but re-read with the rest after a 412: a share recorded by the
      // owner meanwhile must not be written back away.
      let currentSharedWith = parentFolder.sharedWith;
      for (let attempt = 1; attempt <= MAX_FOLDER_UPDATE_RETRIES; attempt++) {
        // The wrapped child key, symmetric under the folder's OWN key - reused
        // both as the document's server-side key envelope entry below and as
        // the FolderEntry's own sharedKey, so a later folder listing can
        // unwrap it locally with no extra request.
        const encryptedKey = await cryptoService.encryptKey(
          documentKey,
          parentFolderKey,
        );
        const newEntry: FolderEntry = {
          ...folderEntryBase,
          // A contribution lives in the contributor's own tree.
          ...(folderOwner !== userId ? { owner: userId } : {}),
          sharedKey: { sharedKey: encryptedKey },
        };
        const newDocuments = [...currentDocuments, newEntry];
        // The folder's own revision is a wire-level precondition, not part of
        // its stored content - never embed it in the payload being encrypted.
        const folderForUpload = {
          documentId: parentFolder.documentId,
          name: parentFolder.name,
          owner: parentFolder.owner,
          key: parentFolder.key,
          type: parentFolder.type,
          documents: newDocuments,
          ...(currentSharedWith ? { sharedWith: currentSharedWith } : {}),
        };
        const newEncryptedParent = await cryptoService.encryptDocument(
          parentFolderKey,
          [new TextEncoder().encode(JSON.stringify(folderForUpload)).buffer],
        );
        try {
          const { folderETag } = await repository.uploadDocument(
            userId,
            folderOwner,
            parentFolder.documentId,
            newEncryptedParent[0],
            currentRevision,
            documentId,
            encryptedContent[0],
            {
              issuer: folderOwner,
              kid: parentFolder.documentId,
              sharedKey: encryptedKey,
            },
            files,
            accessPath,
          );
          return {
            document: documentMetadata,
            parentFolderDocuments: newDocuments,
            parentFolderRevision: folderETag,
          };
        } catch (e) {
          if (
            !(e instanceof PreconditionFailedError) ||
            attempt >= MAX_FOLDER_UPDATE_RETRIES
          ) {
            throw e;
          }
          const reloaded = await reloadFolderDocuments(
            repository,
            folderOwner,
            parentFolder.documentId,
            parentFolderKey,
            accessPath,
          );
          currentDocuments = reloaded.documents;
          currentRevision = reloaded.revision;
          currentSharedWith = reloaded.sharedWith;
        }
      }
      // Unreachable: the final iteration either returns or rethrows.
      throw new PreconditionFailedError("Folder update retries exhausted");
    },

    // Copies `source` (an image, file or public profile this service's counterpart `sourceService`
    // can read) into the tree of `userId` on THIS service's server, with a new id, a new document
    // key and new file ids, and attaches it there without a folder (F10a/F10b). The one key
    // entry `{issuer, kid}` is wrapped with `wrappingKey` (the group key): whoever belongs to
    // the group can read the copy, nobody learns the key of the original. Resolves with where
    // the copy lives, for the message that announces it.
    attachCopy: async (
      userId: string,
      source: DocumentMetadata,
      sourceService: FileReader,
      wrappingKey: JsonWebKey,
      issuer: string,
      kid: string,
    ): Promise<{ documentId: string; owner: string }> => {
      const documentKey = await cryptoService.generateSymmetricKey();
      const documentId = cryptoService.generateUuid();
      // [property of the metadata, new id] for every file the document has.
      const renewed: Record<string, string> = {};
      const fileIds: string[] = [];
      const sourceFileIds: string[] = [];
      const fileProperties = copyableFileProperties(source);
      for (const property of fileProperties) {
        const current = (
          source as unknown as Record<string, string | undefined>
        )[property];
        if (!current) continue;
        sourceFileIds.push(current);
        renewed[property] = cryptoService.generateUuid();
        fileIds.push(renewed[property]);
      }
      const contents = await Promise.all(
        sourceFileIds.map((fileId) =>
          sourceService.loadFileContent(
            source.owner,
            source.documentId,
            fileId,
            source.key,
          ),
        ),
      );
      const metadata = {
        ...source,
        ...renewed,
        documentId,
        owner: userId,
        key: documentKey,
      } as Record<string, unknown>;
      // The revision and the server are facts about the original, not content.
      delete metadata.revision;
      delete metadata.origin;
      const encrypted = await cryptoService.encryptDocument(documentKey, [
        new TextEncoder().encode(JSON.stringify(metadata)).buffer,
        ...contents,
      ]);
      try {
        await repository.attachDocument(
          userId,
          documentId,
          encrypted[0],
          {
            issuer,
            kid,
            sharedKey: await cryptoService.encryptKey(documentKey, wrappingKey),
          },
          fileIds.map((filename, index) => ({
            filename,
            buffer: encrypted[index + 1],
          })),
        );
      } catch (e) {
        // 409: the guest has as many documents on that server as it may have.
        if (e instanceof HttpError && e.status === 409) {
          throw new GuestQuotaExceeded();
        }
        throw e;
      }
      return { documentId, owner: userId };
    },

    // Encrypts and uploads a new file for an EXISTING document (e.g. a
    // replacement profile picture) and returns the new content id.
    storeContent: async (
      userId: string,
      documentId: string,
      documentKey: JsonWebKey,
      content: File,
    ): Promise<string> => {
      const contentId = cryptoService.generateUuid();
      const [encryptedContent] = await cryptoService.encryptDocument(
        documentKey,
        [await content.arrayBuffer()],
      );
      await repository.storeContent(
        userId,
        documentId,
        contentId,
        encryptedContent,
      );
      return contentId;
    },

    // Encrypts and stores updated metadata for an EXISTING document. Pass the
    // revision the document was loaded with (DocumentMetadata.revision) so a
    // concurrent change is rejected with PreconditionFailedError instead of
    // silently overwritten.
    updateDocumentMetadata: async (
      userId: string,
      documentId: string,
      documentKey: JsonWebKey,
      metadata: Record<string, unknown>,
      etag?: string | null,
    ): Promise<string | null> => {
      const payloadBuffer = new TextEncoder().encode(
        JSON.stringify(metadata),
      ).buffer;
      const [encryptedMetadata] = await cryptoService.encryptDocument(
        documentKey,
        [payloadBuffer],
      );
      // Returns the document's new ETag so the caller can keep saving without a
      // re-read (the server 412s a second save that still carries the old one).
      return repository.updateDocumentMetadata(
        userId,
        documentId,
        encryptedMetadata,
        etag,
      );
    },

    getSettings: async (
      user: UserId,
      publicKey: JsonWebKey,
      privateKey: JsonWebKey,
    ): Promise<Settings> => {
      const settingsDocResponse = await repository.loadDocument(user, user);
      const encryptedSettingsDocument = settingsDocResponse.content;

      const encryptedDocumentKey = await repository.loadKey(user, user, "0");
      const decryptedSettingsKey = await cryptoService.decryptKey(
        encryptedDocumentKey.sharedKey,
        publicKey,
        privateKey,
      );

      let documents: string | undefined;
      let chats: string | undefined;
      let profile: string | undefined;
      if (encryptedSettingsDocument.byteLength > 0) {
        const decryptedSettingsDocument = await cryptoService.decryptDocument(
          decryptedSettingsKey,
          encryptedSettingsDocument,
        );
        const payload = JSON.parse(
          new TextDecoder().decode(decryptedSettingsDocument),
        );
        documents = payload.documents;
        chats = payload.chats;
        profile = payload.profile;
      }

      if (!documents || !chats || !profile) {
        throw new Error("Settings document is missing required IDs");
      }

      return { documents, chats, profile, settingsKey: decryptedSettingsKey };
    },

    // See loadKey() above re: `parentFolderKey` doubling as "the other
    // party's public key" and `privateKey` when the key entry is ECDH- rather
    // than folder-wrapped. Rejects with DocumentLoadError (rather than
    // resolving with a placeholder) on any failure - a network error, a wrong
    // key, or unexpected/corrupt content.
    loadDocument: async (
      user: UserId,
      documentId: string,
      parentFolderId: string,
      parentFolderKey: JsonWebKey,
      privateKey?: JsonWebKey,
      // The Access-Path chain header for a document reached through a contact's
      // shared folder (ADR 0009); omit for own-tree or direct-grant access.
      accessPath?: string,
    ): Promise<DocumentMetadata> => {
      try {
        const documentsResponse = await repository.loadDocument(
          user,
          documentId,
          accessPath,
        );
        const encryptedDocumentKey = await repository.loadKey(
          user,
          documentId,
          parentFolderId,
          accessPath,
        );
        const decryptedDocumentKey = await cryptoService.decryptKey(
          encryptedDocumentKey.sharedKey,
          parentFolderKey,
          privateKey,
        );
        // `user` is the account whose tree this document lives in - keep it so
        // later content fetches (loadContent) hit the right namespace even for
        // a document viewed via a chat share, where the key envelope's issuer
        // is the recipient, not the owner. A missing ETag (the server always
        // sends one; only relevant if it somehow didn't) falls back to "" -
        // falsy, so a later read-modify-write of this document sends no
        // If-Match precondition rather than fabricating a fake revision.
        return await decryptDocument(
          documentId,
          documentsResponse.content,
          decryptedDocumentKey,
          user,
          documentsResponse.etag ?? "",
          origin,
        );
      } catch (e) {
        console.error("loadDocument failed for " + documentId, e);
        throw new DocumentLoadError(documentId, e);
      }
    },
    // Loads a document's metadata when its key is ALREADY known - skips the
    // key request loadDocument would otherwise make (e.g. the image detail
    // page already holds the document key, and only needs the original's
    // contentId from the metadata to offer a download).
    loadDocumentWithKey: async (
      owner: string,
      documentId: string,
      documentKey: JsonWebKey,
      accessPath?: string,
    ): Promise<DocumentMetadata> => {
      try {
        const { content, etag } = await repository.loadDocument(
          owner,
          documentId,
          accessPath,
        );
        return await decryptDocument(
          documentId,
          content,
          documentKey,
          owner,
          etag ?? "",
          origin,
        );
      } catch (e) {
        console.error("loadDocumentWithKey failed for " + documentId, e);
        throw new DocumentLoadError(documentId, e);
      }
    },
    // Loads a folder document and then every non-folder child it references, in
    // parallel, dropping folders and children that failed to load. Returns `[]`
    // if the folder itself failed to load. Used wherever a page needs "the
    // images in this folder" - the activity feed, the chat document picker.
    loadFolderChildren: async (
      user: UserId,
      folderId: string,
      folderParentId: string,
      folderParentKey: JsonWebKey,
    ): Promise<DocumentMetadata[]> => {
      let folder: FolderMetadata;
      try {
        const loaded = await service.loadDocument(
          user,
          folderId,
          folderParentId,
          folderParentKey,
        );
        if (loaded.type !== "folder") {
          return [];
        }
        folder = loaded;
      } catch {
        return [];
      }
      const folderKey = folder.key;
      // A single failed child must not sink the whole listing - keep whichever
      // siblings loaded successfully instead of rejecting the entire batch.
      const results = await Promise.allSettled(
        folder.documents.map((entry) =>
          service.loadDocument(user, entry.documentId, folderId, folderKey),
        ),
      );
      return results
        .filter(
          (result): result is PromiseFulfilledResult<DocumentMetadata> =>
            result.status === "fulfilled",
        )
        .map((result) => result.value)
        .filter((child) => child.type !== "folder");
    },
    // Loads and decrypts a single file belonging to `document`. Defaults to
    // the document's medium image; pass `contentId` for a specific file (e.g.
    // a profile picture). Accepts NewDocumentMetadata (not just DocumentMetadata)
    // since a freshly-uploaded, not-yet-reloaded document (unknown `revision`)
    // is otherwise fully usable here - it already has `owner`/`key`.
    loadContent: async (
      document: NewDocumentMetadata,
      contentId?: string,
      accessPath?: string,
    ): Promise<ArrayBuffer> => {
      const fileId =
        contentId ??
        (document.type === "image" ? document.mediumImageId : undefined);
      if (!fileId) {
        throw new Error("Document has no preview image and no contentId given");
      }
      return fetchAndDecryptContent(
        repository,
        document.owner,
        document.documentId,
        fileId,
        document.key,
        accessPath,
      );
    },
    // Fetches and decrypts one file of a document whose key is already known
    // (no metadata request) - used by the image detail page.
    loadFileContent: (
      owner: string,
      documentId: string,
      fileId: string,
      documentKey: JsonWebKey,
      accessPath?: string,
    ): Promise<ArrayBuffer> =>
      fetchAndDecryptContent(
        repository,
        owner,
        documentId,
        fileId,
        documentKey,
        accessPath,
      ),
    // Unwraps a FolderEntry's document key locally from its folder's key.
    loadFolderEntryKey: (
      entry: FolderEntry,
      folderKey: JsonWebKey,
    ): Promise<JsonWebKey> =>
      cryptoService.decryptKey(entry.sharedKey.sharedKey, folderKey),
    // Fetches and decrypts one FolderEntry's own content (its medium/preview
    // image) directly off the entry embedded in the parent folder - unwraps
    // the entry's own key locally from the folder's key (no network round
    // trip) instead of loading the child document's own metadata+key first.
    loadFolderEntryContent: async (
      folderOwner: string,
      entry: FolderEntry,
      folderKey: JsonWebKey,
      accessPath?: string,
    ): Promise<ArrayBuffer> => {
      if (!entry.mediumImageId) {
        throw new Error(`Folder entry ${entry.documentId} has no medium image`);
      }
      const documentKey = await service.loadFolderEntryKey(entry, folderKey);
      return fetchAndDecryptContent(
        repository,
        folderOwner,
        entry.documentId,
        entry.mediumImageId,
        documentKey,
        accessPath,
      );
    },
    allowContributions: (
      userId: string,
      documentId: string,
      grantee: string,
    ): Promise<void> =>
      repository.allowContributions(userId, documentId, grantee),
    denyContributions: (
      userId: string,
      documentId: string,
      grantee: string,
    ): Promise<void> =>
      repository.denyContributions(userId, documentId, grantee),
    // Sharing a document with a contact is structurally the same operation
    // as adding it to any other folder: the document's own symmetric key gets
    // a second keys/{kid} entry, this time wrapped with the chat's shared key
    // (the chat Document's own key, see ContactService.loadChatKey) instead
    // of a folder's. The recipient's userId is used as "kid" so they can find
    // their own copy the same way they'd find a folder-shared one, and as the
    // issuer so the entry grants them the "member" role on this document -
    // they can still decrypt it, as they hold the same chat key.
    //
    // Sharing into a GROUP (ADR 0019 decision 4) reuses the exact same call
    // with two overrides instead of one entry per member: `issuerOverride` is
    // the group's owner (so the single entry grants the "member" role via the
    // group, not the individual contact) and `kidOverride` is the group's own
    // documentId (so any member can find it, wrapped with the group key
    // instead of a 1:1 chat key) - see GroupService.shareDocumentIntoGroup.
    shareDocument: async (
      user: string,
      document: Pick<BaseMetadata, "documentId" | "key">,
      contactUserId: string,
      chatKey: JsonWebKey,
      issuerOverride?: string,
      kidOverride?: string,
    ): Promise<void> => {
      // `key` is required at the type level, but this can still be reached
      // with a missing key across a boundary TypeScript doesn't check (e.g.
      // the test harness's window.documentService, or a future dynamically-
      // typed call site) - fail with a clear message rather than an opaque
      // WebCrypto error inside encryptKey.
      if (!document.key) {
        throw new Error("Document key not found");
      }
      const encryptedKey = await cryptoService.encryptKey(
        document.key,
        chatKey,
      );
      await repository.storeSharedKey(user, document.documentId, {
        issuer: issuerOverride ?? contactUserId,
        kid: kidOverride ?? contactUserId,
        sharedKey: encryptedKey,
      });
    },
  };
  return service;
}

export const documentService = createDocumentService(documentRepository);

// Fetches one file's encrypted content and decrypts it with the given
// document key - the common tail of loadContent (an already-loaded Document)
// and loadFolderEntryContent (a FolderEntry's key unwrapped locally).
async function fetchAndDecryptContent(
  documents: DocumentRepository,
  owner: string,
  documentId: string,
  fileId: string,
  documentKey: JsonWebKey,
  accessPath?: string,
): Promise<ArrayBuffer> {
  const { content } = await documents.loadContent(
    owner,
    documentId,
    fileId,
    accessPath,
  );
  return cryptoService.decryptDocument(documentKey, content);
}

// Re-fetches and decrypts a folder document whose symmetric key we already
// hold, returning just what storeDocument needs to re-apply its change after a
// concurrent-modification 412: the current child list, share list and revision.
async function reloadFolderDocuments(
  documents: DocumentRepository,
  owner: string,
  folderId: string,
  folderKey: JsonWebKey,
  accessPath?: string,
): Promise<{
  documents: FolderEntry[];
  revision: string | null;
  sharedWith: FolderMetadata["sharedWith"];
}> {
  const { content, etag } = await documents.loadDocument(
    owner,
    folderId,
    accessPath,
  );
  const decrypted = await cryptoService.decryptDocument(folderKey, content);
  const payload = JSON.parse(new TextDecoder().decode(decrypted));
  return {
    documents: payload.documents ?? [],
    revision: etag,
    sharedWith: payload.sharedWith,
  };
}

export async function decryptDocument(
  documentId: string,
  encryptedMetadata: ArrayBuffer,
  decryptedDocumentKey: JsonWebKey,
  owner: string,
  revision: string,
  origin?: string,
): Promise<Document> {
  const decryptedMetadataBuffer = await cryptoService.decryptDocument(
    decryptedDocumentKey,
    encryptedMetadata,
  );
  const payloadText = new TextDecoder().decode(decryptedMetadataBuffer);
  const payload = JSON.parse(payloadText);
  const base = {
    documentId,
    name: payload.name,
    owner,
    revision,
    key: decryptedDocumentKey,
    ...(origin ? { origin } : {}),
  };
  switch (payload.type) {
    case "profile":
      return {
        ...base,
        type: "profile",
        emails: payload.emails,
        profileImageId: payload.profileImageId,
        publicProfileId: payload.publicProfileId,
      };
    case "publicProfile":
      return {
        ...base,
        type: "publicProfile",
        avatarId: payload.avatarId,
      };
    case "chatList":
      return {
        ...base,
        type: "chatList",
        contacts: payload.contacts,
        groups: payload.groups,
        sharedFolders: payload.sharedFolders,
      };
    case "chat":
      return {
        ...base,
        type: "chat",
        publicProfiles: payload.publicProfiles,
      };
    case "group":
      return {
        ...base,
        type: "group",
        members: payload.members,
        publicProfiles: payload.publicProfiles,
        memberNames: payload.memberNames,
      };
    case "folder":
      return {
        ...base,
        type: "folder",
        documents: payload.documents,
        sharedWith: payload.sharedWith,
      };
    case "file":
      return {
        ...base,
        type: "file",
        mimeType: payload.mimeType,
        size: payload.size,
        contentId: payload.contentId,
      };
    case "image":
      return {
        ...base,
        type: "image",
        mimeType: payload.mimeType,
        size: payload.size,
        contentId: payload.contentId,
        smallImageId: payload.smallImageId,
        mediumImageId: payload.mediumImageId,
      };
    default:
      throw new Error(
        `Unknown document type "${payload.type}" for document ${documentId}`,
      );
  }
}
