import { useState, useSyncExternalStore } from "react";
import { useTranslation } from "react-i18next";
import {
  accountDeletionNotices,
  subscribeToAccountDeletionNotices,
} from "../api/accountDeletionNotice";
import { useUser } from "../contexts/AuthenticationContext";
import { useDocumentsId, useSettingsKey } from "../contexts/SettingsContext";
import { documentService } from "../document/DocumentService";
import { SharedFolderEntry } from "../document/DocumentMetadata";
import {
  asFolder,
  sharedFolderCopyService,
} from "../folder/SharedFolderCopyService";
import { useBackButton, useTitle } from "../contexts/ActionBarContext";
import { iconTileUrl } from "../components/iconTile";
import {
  useOpenSharedFolder,
  useSharedFolders,
} from "../hooks/useSharedFolders";

// "Shared with me": the folders other users shared with the user in a chat.
export default function SharedWithMe() {
  const { t, i18n } = useTranslation();
  useBackButton("/documents");
  useTitle(t("Shared with me"));
  const { folders, reload } = useSharedFolders();
  const open = useOpenSharedFolder();
  const user = useUser();
  const documentsId = useDocumentsId();
  const settingsKey = useSettingsKey();
  const leaving = useSyncExternalStore(
    subscribeToAccountDeletionNotices,
    accountDeletionNotices,
  );
  // documentId -> "copying" | "copied"
  const [copies, setCopies] = useState<Record<string, string>>({});
  const copy = async (entry: SharedFolderEntry) => {
    setCopies((c) => ({ ...c, [entry.documentId]: "copying" }));
    try {
      const root = await documentService.loadDocument(
        user,
        documentsId,
        user,
        settingsKey,
      );
      await sharedFolderCopyService.copyFolder(user, entry, asFolder(root));
      setCopies((c) => ({ ...c, [entry.documentId]: "copied" }));
    } catch (e) {
      console.error("Failed to copy the shared folder", e);
      // back to the button, which tries again
      setCopies((c) => ({ ...c, [entry.documentId]: "" }));
    }
  };

  return (
    <main>
      <div className="column scroll">
        {folders === undefined ? (
          <progress className="circle"></progress>
        ) : folders === null ? (
          <>
            <p>{t("Could not load the shared folders.")}</p>
            <button onClick={reload}>{t("Retry")}</button>
          </>
        ) : folders.length === 0 ? (
          <p>{t("Nothing has been shared with you yet.")}</p>
        ) : (
          folders.map((entry) => (
            <div key={entry.documentId}>
              <img
                src={iconTileUrl("folder", entry.name || "Folder")}
                alt={entry.name}
                className="small-width small-height"
                style={{ cursor: "pointer" }}
                onClick={() => open(entry)}
              />
              {leaving[entry.owner] && !entry.chatOrigin && (
                <>
                  <p className="small-text">
                    {t("The owner deletes the account on {{date}}.", {
                      date: new Date(leaving[entry.owner]).toLocaleDateString(
                        i18n.language,
                      ),
                    })}
                  </p>
                  <button
                    disabled={copies[entry.documentId] === "copying"}
                    onClick={() => copy(entry)}
                  >
                    {copies[entry.documentId] === "copied"
                      ? t("Copied")
                      : t("Copy to my files")}
                  </button>
                </>
              )}
            </div>
          ))
        )}
      </div>
    </main>
  );
}
