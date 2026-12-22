import { UserId } from "../authentication/UserId";
import { buildChildAccessPath, FolderInfo } from "../contexts/FolderContext";
import DocumentMetadata, {
  FolderEntry,
  FolderMetadata,
  SharedFolderEntry,
} from "../document/DocumentMetadata";
import { documentService } from "../document/DocumentService";
import Document from "../document/Document";

// A folder of another user, as far as the copy needs to know it.
interface Source {
  documentId: string;
  owner: string;
  key: JsonWebKey;
  // The folders above it that are known, for the Access-Path of what lies below.
  folders: Record<string, FolderInfo>;
}

// When an account that shared folders is about to go (ADR 0024), the recipients keep what they
// need: they copy it into their own tree (the existing upload paths, new ids and keys), and the
// contributions they made are hung into a folder of their own, because the shared folder, which
// listed them, disappears with its owner.
export const sharedFolderCopyService = {
  // Copies the shared folder `entry` into a new folder "{name}" in `target`. Returns the number of
  // documents copied. Entries that cannot be read are skipped and counted out.
  copyFolder: async (
    user: UserId,
    entry: SharedFolderEntry,
    target: Document<FolderMetadata>,
  ): Promise<number> => {
    const source: Source = {
      documentId: entry.documentId,
      owner: entry.owner,
      key: entry.folderKey,
      folders: { [entry.documentId]: { owner: entry.owner } },
    };
    return copyInto(user, source, target, entry.name);
  },

  // Copies one document that was shared into a chat or group straight into `target`.
  copyDocument: async (
    user: UserId,
    metadata: DocumentMetadata,
    target: Document<FolderMetadata>,
    accessPath?: string,
  ): Promise<void> => {
    await copyDocument(user, metadata, target, accessPath);
  },

  // Hangs the user's own contributions to the shared folder `entry` into a folder
  // "{prefix} {name}" in `target`, unless it exists there. Returns how many were copied.
  attachContributions: async (
    user: UserId,
    entry: SharedFolderEntry,
    target: Document<FolderMetadata>,
    folderName: string,
  ): Promise<number> => {
    if (
      target.documents.some((d) => d.type === "folder" && d.name === folderName)
    ) {
      return 0;
    }
    const source: Source = {
      documentId: entry.documentId,
      owner: entry.owner,
      key: entry.folderKey,
      folders: { [entry.documentId]: { owner: entry.owner } },
    };
    const mine = await collectOwn(user, source);
    if (mine.length === 0) {
      return 0;
    }
    let parent = await newFolder(user, target, folderName);
    let copied = 0;
    for (const child of mine) {
      parent = await copyDocument(user, child.metadata, parent);
      copied++;
    }
    return copied;
  },
};

// The contributions of `user` anywhere below the folder, loaded.
async function collectOwn(
  user: UserId,
  source: Source,
): Promise<{ metadata: DocumentMetadata }[]> {
  const folder = await loadFolder(user, source);
  const found: { metadata: DocumentMetadata }[] = [];
  for (const child of folder.documents) {
    const owner = child.owner ?? source.owner;
    const loaded = await loadChild(user, source, child, owner);
    if (!loaded) {
      continue;
    }
    if (loaded.type === "folder") {
      found.push(
        ...(await collectOwn(user, {
          documentId: child.documentId,
          owner,
          key: loaded.key,
          folders: {
            ...source.folders,
            [child.documentId]: { parentId: source.documentId, owner },
          },
        })),
      );
    } else if (owner === user) {
      found.push({ metadata: loaded });
    }
  }
  return found;
}

async function copyInto(
  user: UserId,
  source: Source,
  target: Document<FolderMetadata>,
  name: string,
): Promise<number> {
  const source_ = await loadFolder(user, source);
  let parent = await newFolder(user, target, name);
  let copied = 0;
  for (const child of source_.documents) {
    const owner = child.owner ?? source.owner;
    const loaded = await loadChild(user, source, child, owner);
    if (!loaded) {
      continue;
    }
    if (loaded.type === "folder") {
      copied += await copyInto(
        user,
        {
          documentId: child.documentId,
          owner,
          key: loaded.key,
          folders: {
            ...source.folders,
            [child.documentId]: { parentId: source.documentId, owner },
          },
        },
        parent,
        loaded.name,
      );
      // the sub folder changed the parent
      parent = await reload(user, parent);
    } else {
      parent = await copyDocument(
        user,
        loaded,
        parent,
        buildChildAccessPath(
          source.folders,
          user,
          child.documentId,
          owner,
          source.documentId,
          source.owner,
        ),
      );
      copied++;
    }
  }
  return copied;
}

async function loadFolder(
  user: UserId,
  source: Source,
): Promise<FolderMetadata> {
  const loaded = await documentService.loadDocumentWithKey(
    source.owner,
    source.documentId,
    source.key,
    buildChildAccessPath(
      source.folders,
      user,
      source.documentId,
      source.owner,
      source.documentId,
      source.owner,
    ),
  );
  return asFolder(loaded);
}

// A child of the folder, or undefined if it cannot be read (it is skipped then).
async function loadChild(
  user: UserId,
  source: Source,
  child: FolderEntry,
  owner: string,
): Promise<DocumentMetadata | undefined> {
  try {
    const key = await documentService.loadFolderEntryKey(child, source.key);
    return await documentService.loadDocumentWithKey(
      owner,
      child.documentId,
      key,
      buildChildAccessPath(
        source.folders,
        user,
        child.documentId,
        owner,
        source.documentId,
        source.owner,
      ),
    );
  } catch (e) {
    console.warn(`Could not read ${child.documentId} to copy it`, e);
    return undefined;
  }
}

async function newFolder(
  user: UserId,
  parent: Document<FolderMetadata>,
  name: string,
): Promise<Document<FolderMetadata>> {
  const result = await documentService.storeFolder(
    user,
    name,
    parent,
    parent.key,
  );
  return reload(user, {
    ...result.document,
    type: "folder",
    documents: [],
  } as Document<FolderMetadata>);
}

async function reload(
  user: UserId,
  folder: Document<FolderMetadata>,
): Promise<Document<FolderMetadata>> {
  const loaded = await documentService.loadDocumentWithKey(
    user,
    folder.documentId,
    folder.key,
  );
  return asFolder(loaded);
}

// Copies one file or image below `parent` and returns the parent as it is now.
async function copyDocument(
  user: UserId,
  metadata: DocumentMetadata,
  parent: Document<FolderMetadata>,
  accessPath?: string,
): Promise<Document<FolderMetadata>> {
  if (metadata.type !== "file" && metadata.type !== "image") {
    return parent;
  }
  const content = await documentService.loadFileContent(
    metadata.owner,
    metadata.documentId,
    metadata.contentId,
    metadata.key,
    accessPath,
  );
  const result = await documentService.storeDocument(
    user,
    new File([content], metadata.name, { type: metadata.mimeType }),
    parent,
    parent.key,
  );
  return {
    ...parent,
    documents: result.parentFolderDocuments,
    // the server answers every write with the new revision
    revision: result.parentFolderRevision as string,
  };
}

// The document as the folder it must be: the caller knows the id names a folder.
export function asFolder(document: DocumentMetadata): FolderMetadata {
  return document as FolderMetadata;
}
