import { useState, useSyncExternalStore } from "react";
import { useTranslation } from "react-i18next";
import {
  accountDeletionNotices,
  subscribeToAccountDeletionNotices,
} from "../api/accountDeletionNotice";
import { useUser } from "../contexts/AuthenticationContext";
import { useDocumentsId, useSettingsKey } from "../contexts/SettingsContext";
import Document from "../document/Document";
import { documentService } from "../document/DocumentService";
import {
  asFolder,
  sharedFolderCopyService,
} from "../folder/SharedFolderCopyService";

// Under a document that was shared into a chat or group by an account that is about to be deleted
// (ADR 0024): the button that copies it into the own files.
export function KeepSharedDocument({
  document,
  accessPath,
}: {
  document: Document;
  accessPath?: string;
}) {
  const { t } = useTranslation();
  const user = useUser();
  const documentsId = useDocumentsId();
  const settingsKey = useSettingsKey();
  const leaving = useSyncExternalStore(
    subscribeToAccountDeletionNotices,
    accountDeletionNotices,
  );
  // "copying" | "copied" | "" (nothing yet, or failed)
  const [copy, setCopy] = useState("");
  if (!leaving[document.owner]) {
    return null;
  }
  const keep = async () => {
    setCopy("copying");
    try {
      const root = await documentService.loadDocument(
        user,
        documentsId,
        user,
        settingsKey,
      );
      await sharedFolderCopyService.copyDocument(
        user,
        document,
        asFolder(root),
        accessPath,
      );
      setCopy("copied");
    } catch (e) {
      console.error("Failed to copy the shared document", e);
      setCopy("");
    }
  };
  return (
    <button disabled={copy === "copying"} onClick={keep}>
      {copy === "copied" ? t("Copied") : t("Copy to my files")}
    </button>
  );
}
