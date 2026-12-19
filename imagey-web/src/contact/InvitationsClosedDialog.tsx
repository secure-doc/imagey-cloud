import { useTranslation } from "react-i18next";

// Shown when the server answers a contact request to an unknown address with
// 403 (registration.mode closed: no new accounts, so no invitations either).
export default function InvitationsClosedDialog({
  onClose,
}: {
  onClose: () => void;
}) {
  const { t } = useTranslation();
  return (
    <dialog className="surface-bright active" open>
      <p>{t("New users cannot be invited on this server.")}</p>
      <nav className="right-align no-space">
        <button className="transparent link" type="button" onClick={onClose}>
          {t("Close")}
        </button>
      </nav>
    </dialog>
  );
}
