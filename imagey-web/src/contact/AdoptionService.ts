import { cryptoService } from "../authentication/CryptoService";
import { UserId } from "../authentication/UserId";
import { documentRepository } from "../document/DocumentRepository";
import { documentService } from "../document/DocumentService";
import { ContactEntry, GroupEntry } from "../document/DocumentMetadata";
import { adoptionRepository } from "./AdoptionRepository";
import {
  loadChatsDocument,
  contactService,
  updateChatList,
} from "./ContactService";
import i18n from "../translation/i18n";
import {
  asFolder,
  sharedFolderCopyService,
} from "../folder/SharedFolderCopyService";
import { loadGroupContent } from "./GroupService";

// Taking over the chats and groups of a counterpart whose account is scheduled for deletion
// (ADR 0024): the server moves the ciphertext, this makes the chat ours - a key entry in our own
// tree like the one every owner has, our own "chats" entry and, for a group, the member list.
export const adoptionService = {
  // Hangs what the user contributed to the shared folders of `owner` into folders of their own
  // ("From {name}" in the root), because the folders listing them leave with the owner. Returns
  // the number of documents saved; a folder that exists in the root already is left alone.
  keepContributions: async (
    user: UserId,
    owner: UserId,
    chatsId: string,
    documentsId: string,
    settingsKey: JsonWebKey,
  ): Promise<number> => {
    const chats = await loadChatsDocument(user, chatsId, settingsKey);
    const folders = (chats.sharedFolders ?? []).filter(
      (f) => f.owner === owner && !f.chatOrigin,
    );
    let saved = 0;
    for (const folder of folders) {
      const root = await documentService.loadDocument(
        user,
        documentsId,
        user,
        settingsKey,
      );
      saved += await sharedFolderCopyService.attachContributions(
        user,
        folder,
        asFolder(root),
        i18n.t("From {{name}}", { name: folder.name }),
      );
    }
    return saved;
  },

  // Adopts every 1:1 chat and group `owner` has with the user (on the own server). Returns how many
  // entries changed hands; a retry after a failure picks up where it stopped.
  adoptAllFrom: async (
    user: UserId,
    owner: UserId,
    chatsId: string,
    settingsKey: JsonWebKey,
  ): Promise<number> => {
    const chats = await loadChatsDocument(user, chatsId, settingsKey);
    const contacts = chats.contacts.filter(
      (c) => c.owner === owner && !c.chatOrigin,
    );
    const groups = chats.groups.filter(
      (g) => g.owner === owner && !g.chatOrigin,
    );
    const newOwners = new Map<string, UserId>();

    for (const contact of contacts) {
      const { key } = await contactService.loadChatKey(
        user,
        contact,
        chatsId,
        chats.key,
      );
      const result = await adoptionRepository.adopt(
        user,
        contact.chatId,
        owner,
      );
      if (result.adopted) {
        await fileOwnKey(user, contact.chatId, chatsId, chats.key, key);
      }
      newOwners.set(contact.chatId, result.adopted ? user : result.owner);
    }

    for (const group of groups) {
      // a group of somebody else is always cached with its key (see GroupService)
      const groupKey = group.groupKey!;
      const result = await adoptionRepository.adopt(user, group.groupId, owner);
      if (result.adopted) {
        await fileOwnKey(user, group.groupId, chatsId, chats.key, groupKey);
        await dropMember(user, group.groupId, groupKey, owner);
      }
      newOwners.set(group.groupId, result.adopted ? user : result.owner);
    }

    if (newOwners.size === 0) {
      return 0;
    }
    await updateChatList(user, chats, (list) => ({
      ...list,
      contacts: list.contacts.map((c) =>
        newOwners.has(c.chatId) ? { ...c, owner: newOwners.get(c.chatId)! } : c,
      ),
      groups: list.groups.map((g) =>
        newOwners.has(g.groupId)
          ? { ...g, owner: newOwners.get(g.groupId)! }
          : g,
      ),
    }));
    return newOwners.size;
  },
};

// The key entry every owner has: the document key wrapped under the key of the own "chats" document.
async function fileOwnKey(
  user: UserId,
  documentId: string,
  chatsId: string,
  chatsKey: JsonWebKey,
  documentKey: JsonWebKey,
) {
  await documentRepository.storeSharedKey(user, documentId, {
    issuer: user,
    kid: chatsId,
    sharedKey: await cryptoService.encryptKey(documentKey, chatsKey),
  });
}

// The leaving owner is no member of the group any more.
async function dropMember(
  user: UserId,
  groupId: string,
  groupKey: JsonWebKey,
  leaving: UserId,
) {
  const { metadata, revision } = await loadGroupContent(
    user,
    groupId,
    groupKey,
  );
  await documentService.updateDocumentMetadata(
    user,
    groupId,
    groupKey,
    {
      name: metadata.name,
      type: "group",
      members: metadata.members.filter((m) => m !== leaving),
      publicProfiles: metadata.publicProfiles,
      memberNames: metadata.memberNames,
    },
    revision,
  );
}

// A chat or group that is gone from its owner's tree may just have been adopted by somebody else
// while the page still held the old entry (ADR 0024): looks, for a few seconds, whether the
// "chats" document names another owner by now, and then lets `follow` point the page at it.
// Without a new owner `gone` runs - then the account really is gone.
// Points the entry at its new owner in whatever state holds the chat list.
type OwnerPatch = <
  I extends { contacts: ContactEntry[]; groups: GroupEntry[] },
>(
  info: I | undefined,
) => I | undefined;

export async function followAdoption(
  user: UserId,
  chatsId: string,
  settingsKey: JsonWebKey,
  entry: { chatId?: string; groupId?: string; userId?: string; owner: string },
  apply: (update: OwnerPatch) => void,
  gone: () => void,
  attempts = 6,
): Promise<void> {
  try {
    for (let attempt = 0; attempt < attempts; attempt++) {
      const chats = await loadChatsDocument(user, chatsId, settingsKey);
      const now = entry.groupId
        ? chats.groups.find((g) => g.groupId === entry.groupId)
        : chats.contacts.find((c) => c.userId === entry.userId);
      if (now && now.owner !== entry.owner) {
        const owner = now.owner;
        apply(
          (info) =>
            info && {
              ...info,
              contacts: info.contacts.map((c) =>
                c.userId === entry.userId ? { ...c, owner } : c,
              ),
              groups: info.groups.map((g) =>
                g.groupId === entry.groupId ? { ...g, owner } : g,
              ),
            },
        );
        return;
      }
      await new Promise((resolve) => setTimeout(resolve, 1000));
    }
  } catch (e) {
    console.warn("Could not look for a new owner", e);
  }
  gone();
}
