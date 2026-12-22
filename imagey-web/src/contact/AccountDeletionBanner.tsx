import { useSyncExternalStore } from "react";
import { useTranslation } from "react-i18next";
import {
  accountDeletionNotices,
  subscribeToAccountDeletionNotices,
} from "../api/accountDeletionNotice";
import { ContactEntry } from "../document/DocumentMetadata";

// Tells which of the contacts are about to delete their account (ADR 0024).
export default function AccountDeletionBanner({
  contacts,
}: {
  contacts: ContactEntry[];
}) {
  const { t, i18n } = useTranslation();
  const notices = useSyncExternalStore(
    subscribeToAccountDeletionNotices,
    accountDeletionNotices,
  );
  const leaving = contacts.filter((c) => notices[c.userId]);
  return (
    <>
      {leaving.map((contact) => (
        <div className="padding small-text" key={contact.userId}>
          {t("{{name}} deletes the account on {{date}}.", {
            name: contact.name,
            date: new Date(notices[contact.userId]).toLocaleDateString(
              i18n.language,
            ),
          })}
        </div>
      ))}
    </>
  );
}
